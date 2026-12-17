/*
 * spectrum_capture_jni.cpp — WASAPI 默认输出设备环回采集（P2，2026-12-17）
 *
 * 为什么需要：上游 Rust 频谱 API（spectrum_feed_pcm）只接受 PCM，不会自己采音频；
 * 本插件运行在 SPW 宿主进程里，拿不到宿主解码器的 PCM。这里用 Windows 默认渲染
 * 端点的环回采集拿系统正在播放的声音（与上游 Windows runner 的 WASAPI 思路一致），
 * 把原始交错 PCM 暂存在内存，由 Kotlin 上层定时 TakePcm → SpectrumEngine.feedPcm。
 *
 * 这是设备环回（eRender/eConsole），会混入其它应用的声音；仅作可视化，不用于识曲。
 * 许可证：MIT（本项目自有实现）。
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <mmreg.h>
#include <jni.h>
#include <objbase.h>

#include <atomic>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

namespace {

const size_t kMaxBufferBytes = 4 * 1024 * 1024;
std::mutex g_mu;
std::vector<unsigned char> g_pcm;
std::atomic<bool> g_running{false};
std::atomic<bool> g_started{false};
std::atomic<bool> g_failed{false};
std::thread g_thread;
std::atomic<int> g_sampleRate{0};
std::atomic<int> g_channels{0};
std::atomic<int> g_encoding{0};

void appendBytes(const unsigned char* data, size_t len) {
    if (data == nullptr || len == 0) return;
    std::lock_guard<std::mutex> lk(g_mu);
    if (g_pcm.size() + len > kMaxBufferBytes) {
        // 消费端跟不上时丢最旧的一半，保持内存有界并保留最新声音
        size_t drop = g_pcm.size() > kMaxBufferBytes / 2 ? g_pcm.size() - kMaxBufferBytes / 2 : 0;
        if (drop > 0) g_pcm.erase(g_pcm.begin(), g_pcm.begin() + (long long)drop);
        if (g_pcm.size() + len > kMaxBufferBytes) { g_pcm.clear(); }
    }
    g_pcm.insert(g_pcm.end(), data, data + len);
}

/** 混合格式 → 上游 SpectrumEngine 编码常量（3=int8/2=int16/4=float32）；不支持返回 0。 */
int encodingOf(const WAVEFORMATEX* wf) {
    if (wf == nullptr) return 0;
    if (wf->wFormatTag == WAVE_FORMAT_IEEE_FLOAT) return 4;
    if (wf->wFormatTag == WAVE_FORMAT_PCM) return wf->wBitsPerSample == 8 ? 3 : 2;
    if (wf->wFormatTag == WAVE_FORMAT_EXTENSIBLE) {
        const WAVEFORMATEXTENSIBLE* ext = reinterpret_cast<const WAVEFORMATEXTENSIBLE*>(wf);
        // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT / _PCM 的 Data1 分别是 3 / 1
        if (ext->SubFormat.Data1 == 3) return 4;
        if (ext->SubFormat.Data1 == 1) return wf->wBitsPerSample == 8 ? 3 : 2;
    }
    return 0;
}

void captureThread() {
    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioClient* client = nullptr;
    IAudioCaptureClient* capture = nullptr;
    WAVEFORMATEX* wf = nullptr;
    bool clientStarted = false;
    do {
        HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&enumerator));
        if (FAILED(hr) || enumerator == nullptr) break;
        hr = enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device);
        if (FAILED(hr) || device == nullptr) break;
        hr = device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, reinterpret_cast<void**>(&client));
        if (FAILED(hr) || client == nullptr) break;
        hr = client->GetMixFormat(&wf);
        if (FAILED(hr) || wf == nullptr) break;
        const int enc = encodingOf(wf);
        if (enc == 0) break;
        g_sampleRate.store((int)wf->nSamplesPerSec);
        g_channels.store((int)wf->nChannels);
        g_encoding.store(enc);
        // 环回采集要求共享模式 + LOOPBACK；1 秒缓冲足够抵抗调度抖动
        hr = client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 10000000, 0, wf, nullptr);
        if (FAILED(hr)) break;
        hr = client->GetService(__uuidof(IAudioCaptureClient), reinterpret_cast<void**>(&capture));
        if (FAILED(hr) || capture == nullptr) break;
        hr = client->Start();
        if (FAILED(hr)) break;
        clientStarted = true;
        g_started.store(true);
        while (g_running.load(std::memory_order_relaxed)) {
            UINT32 packet = 0;
            if (FAILED(capture->GetNextPacketSize(&packet))) break;
            while (packet > 0 && g_running.load(std::memory_order_relaxed)) {
                BYTE* data = nullptr;
                UINT32 frames = 0;
                DWORD flags = 0;
                hr = capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr);
                if (FAILED(hr)) break;
                if (frames > 0) {
                    const size_t bytes = (size_t)frames * (size_t)wf->nBlockAlign;
                    if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0) {
                        static const unsigned char kZero[4096] = {0};
                        size_t left = bytes;
                        while (left > 0) { size_t n = left > sizeof(kZero) ? sizeof(kZero) : left; appendBytes(kZero, n); left -= n; }
                    } else {
                        appendBytes(data, bytes);
                    }
                }
                capture->ReleaseBuffer(frames);
                if (FAILED(capture->GetNextPacketSize(&packet))) break;
            }
            Sleep(15);
        }
    } while (false);

    if (clientStarted && client != nullptr) client->Stop();
    if (capture != nullptr) capture->Release();
    if (wf != nullptr) CoTaskMemFree(wf);
    if (client != nullptr) client->Release();
    if (device != nullptr) device->Release();
    if (enumerator != nullptr) enumerator->Release();
    if (SUCCEEDED(coHr)) CoUninitialize();
    if (!g_started.load()) g_failed.store(true);
    g_started.store(true); // 让 Start 等待方退出循环，由 g_failed 区分成败
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureActive(JNIEnv*, jclass) {
    return g_running.load() ? JNI_TRUE : JNI_FALSE;
}

/** 返回采集到的 PCM 采样率；失败返回 0（线程内初始化失败或设备不可用）。 */
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureStart(JNIEnv*, jclass) {
    if (g_running.load()) return g_sampleRate.load();
    {
        std::lock_guard<std::mutex> lk(g_mu);
        g_pcm.clear();
    }
    g_started.store(false);
    g_failed.store(false);
    g_sampleRate.store(0); g_channels.store(0); g_encoding.store(0);
    g_running.store(true);
    try {
        if (g_thread.joinable()) g_thread.join();
        g_thread = std::thread(captureThread);
    } catch (...) {
        g_running.store(false);
        return 0;
    }
    // 最多等 3 秒初始化的结果（与上游 Windows capture 一致）
    for (int i = 0; i < 300 && !g_started.load(); ++i) Sleep(10);
    if (!g_started.load()) {
        g_running.store(false);
        if (g_thread.joinable()) g_thread.join();
        return 0;
    }
    if (g_failed.load() || g_sampleRate.load() <= 0) {
        g_running.store(false);
        if (g_thread.joinable()) g_thread.join();
        return 0;
    }
    return g_sampleRate.load();
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureStop(JNIEnv*, jclass) {
    g_running.store(false);
    if (g_thread.joinable()) g_thread.join();
    std::lock_guard<std::mutex> lk(g_mu);
    g_pcm.clear();
}

JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureSampleRate(JNIEnv*, jclass) { return g_sampleRate.load(); }
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureChannels(JNIEnv*, jclass) { return g_channels.load(); }
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureEncoding(JNIEnv*, jclass) { return g_encoding.load(); }

/** 取走并清空当前缓冲的原始交错 PCM（无数据时返回空数组）。 */
JNIEXPORT jbyteArray JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureTake(JNIEnv* env, jclass) {
    std::vector<unsigned char> out;
    {
        std::lock_guard<std::mutex> lk(g_mu);
        out.swap(g_pcm);
    }
    jbyteArray arr = env->NewByteArray((jsize)out.size());
    if (arr != nullptr && !out.empty()) {
        env->SetByteArrayRegion(arr, 0, (jsize)out.size(), reinterpret_cast<const jbyte*>(out.data()));
    }
    return arr;
}

} // extern "C"
