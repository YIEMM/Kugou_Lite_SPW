// 原生 Windows Media Foundation (IMFMediaEngine) 离屏帧服务视频播放器 JNI。
//
// 用于在 Salt Player 的 Compose 画布内直接内嵌播放 MV：
// - 无需外部浏览器窗口，无需 SPW Media Runtime；
// - 音频由 Media Foundation 原生管线直接播放（自带音画同步、音量、Seek、暂停）；
// - 视频帧通过 D3D11 + IMFMediaEngine::TransferVideoFrame 硬件解码并回读为
//   BGRA/XRGB 32-bit IntArray，直接喂给 Compose ImageBitmap 渲染。

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <d3d11.h>
#include <dxgi.h>
#include <mfapi.h>
#include <mfmediaengine.h>
#include <mferror.h>
#include <oleauto.h>
#include <jni.h>

#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>

namespace {

std::mutex g_err_mu;
std::string g_last_error;

void set_last_error(const std::string& msg) {
    std::lock_guard<std::mutex> lk(g_err_mu);
    g_last_error = msg;
}

std::string hr_msg(const char* step, HRESULT hr) {
    char buf[192];
    std::snprintf(buf, sizeof(buf), "%s failed (hr=0x%08lX)", step, static_cast<unsigned long>(hr));
    return std::string(buf);
}

struct CoInitGuard {
    bool should_uninit = false;
    CoInitGuard() {
        HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        if (hr == S_OK || hr == S_FALSE) {
            should_uninit = true;
        }
    }
    ~CoInitGuard() {
        if (should_uninit) {
            CoUninitialize();
        }
    }
};

std::once_flag g_mf_once;
HRESULT g_mf_init_hr = E_FAIL;

HRESULT ensure_mf_started() {
    std::call_once(g_mf_once, []() {
        g_mf_init_hr = MFStartup(MF_VERSION, MFSTARTUP_FULL);
    });
    return g_mf_init_hr;
}

class MediaEngineCallback final : public IMFMediaEngineNotify {
public:
    std::atomic<bool> ready{false};
    std::atomic<bool> ended{false};
    std::atomic<int> error_code{0};

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IMFMediaEngineNotify)) {
            *ppv = static_cast<IMFMediaEngineNotify*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return ++ref_count_;
    }

    STDMETHODIMP_(ULONG) Release() override {
        ULONG c = --ref_count_;
        if (c == 0) delete this;
        return c;
    }

    STDMETHODIMP EventNotify(DWORD event, DWORD_PTR param1, DWORD /*param2*/) override {
        switch (event) {
            case MF_MEDIA_ENGINE_EVENT_LOADEDMETADATA:
            case MF_MEDIA_ENGINE_EVENT_CANPLAY:
            case MF_MEDIA_ENGINE_EVENT_PLAYING:
                ready.store(true, std::memory_order_release);
                ended.store(false, std::memory_order_release);
                break;
            case MF_MEDIA_ENGINE_EVENT_ENDED:
                ended.store(true, std::memory_order_release);
                break;
            case MF_MEDIA_ENGINE_EVENT_ERROR:
                error_code.store(static_cast<int>(param1), std::memory_order_release);
                break;
            default:
                break;
        }
        return S_OK;
    }

private:
    std::atomic<ULONG> ref_count_{1};
};

struct MvSession {
    std::mutex mu;
    ID3D11Device* d3d_device = nullptr;
    ID3D11DeviceContext* d3d_context = nullptr;
    IMFDXGIDeviceManager* dxgi_manager = nullptr;
    IMFMediaEngine* engine = nullptr;
    MediaEngineCallback* callback = nullptr;

    ID3D11Texture2D* render_tex = nullptr;
    // 双缓冲 Staging 纹理：当前帧异步 DMA 拷贝，同时 CPU 回读上一帧，消除每帧 GPU 管线停顿
    ID3D11Texture2D* staging_tex[2] = { nullptr, nullptr };
    UINT tex_w = 0;
    UINT tex_h = 0;
    int staging_write_idx = 0;
    bool has_staged_frame = false;

    void release_textures() {
        for (int i = 0; i < 2; ++i) {
            if (staging_tex[i]) { staging_tex[i]->Release(); staging_tex[i] = nullptr; }
        }
        if (render_tex) { render_tex->Release(); render_tex = nullptr; }
        tex_w = 0;
        tex_h = 0;
        staging_write_idx = 0;
        has_staged_frame = false;
    }

    bool ensure_textures(UINT w, UINT h) {
        if (render_tex && staging_tex[0] && staging_tex[1] && tex_w == w && tex_h == h) {
            return true;
        }
        release_textures();

        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = w;
        desc.Height = h;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        desc.SampleDesc.Count = 1;
        desc.SampleDesc.Quality = 0;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;

        HRESULT hr = d3d_device->CreateTexture2D(&desc, nullptr, &render_tex);
        if (FAILED(hr)) {
            release_textures();
            return false;
        }

        desc.Usage = D3D11_USAGE_STAGING;
        desc.BindFlags = 0;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;

        for (int i = 0; i < 2; ++i) {
            hr = d3d_device->CreateTexture2D(&desc, nullptr, &staging_tex[i]);
            if (FAILED(hr)) {
                release_textures();
                return false;
            }
        }

        tex_w = w;
        tex_h = h;
        return true;
    }

    void close() {
        std::lock_guard<std::mutex> lk(mu);
        if (engine) {
            engine->Pause();
            engine->Shutdown();
            engine->Release();
            engine = nullptr;
        }
        release_textures();
        if (dxgi_manager) { dxgi_manager->Release(); dxgi_manager = nullptr; }
        if (d3d_context) { d3d_context->Release(); d3d_context = nullptr; }
        if (d3d_device) { d3d_device->Release(); d3d_device = nullptr; }
        if (callback) { callback->Release(); callback = nullptr; }
    }

    ~MvSession() {
        close();
    }
};

std::wstring utf8_to_wide(const char* utf8) {
    if (!utf8 || !*utf8) return L"";
    int n = MultiByteToWideChar(CP_UTF8, 0, utf8, -1, nullptr, 0);
    if (n <= 1) return L"";
    std::wstring out(static_cast<size_t>(n - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8, -1, out.data(), n);
    return out;
}

HRESULT create_d3d11_device(ID3D11Device** out_dev, ID3D11DeviceContext** out_ctx) {
    static const D3D_FEATURE_LEVEL levels[] = {
        D3D_FEATURE_LEVEL_11_1,
        D3D_FEATURE_LEVEL_11_0,
        D3D_FEATURE_LEVEL_10_1,
        D3D_FEATURE_LEVEL_10_0,
    };
    UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;
    HRESULT hr = D3D11CreateDevice(
        nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags,
        levels, ARRAYSIZE(levels), D3D11_SDK_VERSION,
        out_dev, nullptr, out_ctx
    );
    if (FAILED(hr)) {
        flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT;
        hr = D3D11CreateDevice(
            nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags,
            levels, ARRAYSIZE(levels), D3D11_SDK_VERSION,
            out_dev, nullptr, out_ctx
        );
    }
    if (FAILED(hr)) {
        hr = D3D11CreateDevice(
            nullptr, D3D_DRIVER_TYPE_WARP, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            levels, ARRAYSIZE(levels), D3D11_SDK_VERSION,
            out_dev, nullptr, out_ctx
        );
    }
    if (SUCCEEDED(hr) && *out_dev) {
        ID3D10Multithread* mt = nullptr;
        if (SUCCEEDED((*out_dev)->QueryInterface(__uuidof(ID3D10Multithread), reinterpret_cast<void**>(&mt))) && mt) {
            mt->SetMultithreadProtected(TRUE);
            mt->Release();
        }
    }
    return hr;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvOpen(JNIEnv* env, jclass, jstring jUrl) {
    if (!jUrl) {
        set_last_error("url is null");
        return 0;
    }
    const char* raw = env->GetStringUTFChars(jUrl, nullptr);
    if (!raw) {
        set_last_error("GetStringUTFChars failed");
        return 0;
    }
    std::wstring wurl = utf8_to_wide(raw);
    env->ReleaseStringUTFChars(jUrl, raw);
    if (wurl.empty()) {
        set_last_error("url is empty");
        return 0;
    }

    CoInitGuard co;
    HRESULT hr = ensure_mf_started();
    if (FAILED(hr)) {
        set_last_error(hr_msg("MFStartup", hr));
        return 0;
    }

    auto* session = new MvSession();

    hr = create_d3d11_device(&session->d3d_device, &session->d3d_context);
    if (FAILED(hr)) {
        set_last_error(hr_msg("D3D11CreateDevice", hr));
        delete session;
        return 0;
    }

    UINT reset_token = 0;
    hr = MFCreateDXGIDeviceManager(&reset_token, &session->dxgi_manager);
    if (FAILED(hr)) {
        set_last_error(hr_msg("MFCreateDXGIDeviceManager", hr));
        delete session;
        return 0;
    }

    hr = session->dxgi_manager->ResetDevice(session->d3d_device, reset_token);
    if (FAILED(hr)) {
        set_last_error(hr_msg("IMFDXGIDeviceManager::ResetDevice", hr));
        delete session;
        return 0;
    }

    IMFAttributes* attrs = nullptr;
    hr = MFCreateAttributes(&attrs, 4);
    if (FAILED(hr)) {
        set_last_error(hr_msg("MFCreateAttributes", hr));
        delete session;
        return 0;
    }

    session->callback = new MediaEngineCallback();
    attrs->SetUnknown(MF_MEDIA_ENGINE_CALLBACK, session->callback);
    attrs->SetUnknown(MF_MEDIA_ENGINE_DXGI_MANAGER, session->dxgi_manager);
    attrs->SetUINT32(MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT, DXGI_FORMAT_B8G8R8A8_UNORM);

    IMFMediaEngineClassFactory* factory = nullptr;
    hr = CoCreateInstance(
        CLSID_MFMediaEngineClassFactory,
        nullptr,
        CLSCTX_INPROC_SERVER,
        __uuidof(IMFMediaEngineClassFactory),
        reinterpret_cast<void**>(&factory)
    );
    if (FAILED(hr)) {
        attrs->Release();
        set_last_error(hr_msg("CoCreateInstance(MFMediaEngineClassFactory)", hr));
        delete session;
        return 0;
    }

    hr = factory->CreateInstance(0, attrs, &session->engine);
    factory->Release();
    attrs->Release();
    if (FAILED(hr) || !session->engine) {
        set_last_error(hr_msg("IMFMediaEngineClassFactory::CreateInstance", hr));
        delete session;
        return 0;
    }

    session->engine->SetAutoPlay(TRUE);
    session->engine->SetVolume(1.0);

    BSTR bstr = SysAllocString(wurl.c_str());
    hr = session->engine->SetSource(bstr);
    SysFreeString(bstr);
    if (FAILED(hr)) {
        set_last_error(hr_msg("IMFMediaEngine::SetSource", hr));
        delete session;
        return 0;
    }

    session->engine->Load();
    session->engine->Play();
    set_last_error("");
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvPlay(JNIEnv*, jclass, jlong handle) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s) return;
    CoInitGuard co;
    std::lock_guard<std::mutex> lk(s->mu);
    if (s->engine) s->engine->Play();
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvPause(JNIEnv*, jclass, jlong handle) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s) return;
    CoInitGuard co;
    std::lock_guard<std::mutex> lk(s->mu);
    if (s->engine) s->engine->Pause();
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvSeek(JNIEnv*, jclass, jlong handle, jdouble seconds) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s) return;
    CoInitGuard co;
    std::lock_guard<std::mutex> lk(s->mu);
    if (s->engine && std::isfinite(seconds)) {
        s->has_staged_frame = false;
        s->engine->SetCurrentTime(seconds < 0.0 ? 0.0 : seconds);
    }
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvSetVolume(JNIEnv*, jclass, jlong handle, jdouble volume01) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s) return;
    CoInitGuard co;
    std::lock_guard<std::mutex> lk(s->mu);
    if (s->engine && std::isfinite(volume01)) {
        double v = volume01 < 0.0 ? 0.0 : (volume01 > 1.0 ? 1.0 : volume01);
        s->engine->SetVolume(v);
    }
}

JNIEXPORT jboolean JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvGetState(
    JNIEnv* env, jclass, jlong handle, jdoubleArray outState4
) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s || !outState4 || env->GetArrayLength(outState4) < 4) return JNI_FALSE;
    CoInitGuard co;
    std::lock_guard<std::mutex> lk(s->mu);
    if (!s->engine) return JNI_FALSE;

    double pos = s->engine->GetCurrentTime();
    double dur = s->engine->GetDuration();
    if (!std::isfinite(pos) || pos < 0.0) pos = 0.0;
    if (!std::isfinite(dur) || dur < 0.0) dur = 0.0;
    BOOL paused = s->engine->IsPaused();
    int err = s->callback ? s->callback->error_code.load(std::memory_order_acquire) : 0;

    jdouble vals[4] = { pos, dur, paused ? 1.0 : 0.0, static_cast<jdouble>(err) };
    env->SetDoubleArrayRegion(outState4, 0, 4, vals);
    return JNI_TRUE;
}

JNIEXPORT jintArray JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvPollFrame(
    JNIEnv* env, jclass, jlong handle, jintArray outDims2
) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s || !outDims2 || env->GetArrayLength(outDims2) < 2) return nullptr;
    CoInitGuard co;
    std::lock_guard<std::mutex> lk(s->mu);
    if (!s->engine || !s->d3d_device || !s->d3d_context) return nullptr;

    LONGLONG pts = 0;
    if (s->engine->OnVideoStreamTick(&pts) != S_OK) {
        return nullptr;
    }

    DWORD nw = 0, nh = 0;
    if (FAILED(s->engine->GetNativeVideoSize(&nw, &nh)) || nw == 0 || nh == 0) {
        return nullptr;
    }

    // 限制最大宽度为 1280，兼顾 1080P 清晰度与每帧 CPU/内存回读延迟（<1ms）
    UINT tw = static_cast<UINT>(nw);
    UINT th = static_cast<UINT>(nh);
    constexpr UINT MAX_W = 1280;
    if (tw > MAX_W) {
        th = static_cast<UINT>((static_cast<uint64_t>(th) * MAX_W) / tw);
        tw = MAX_W;
    }
    tw = (tw + 1) & ~1u;
    th = (th + 1) & ~1u;
    if (tw < 2 || th < 2) return nullptr;

    if (!s->ensure_textures(tw, th)) {
        return nullptr;
    }

    IDXGISurface* surface = nullptr;
    HRESULT hr = s->render_tex->QueryInterface(__uuidof(IDXGISurface), reinterpret_cast<void**>(&surface));
    if (FAILED(hr) || !surface) {
        return nullptr;
    }

    RECT dst{ 0, 0, static_cast<LONG>(tw), static_cast<LONG>(th) };
    MFARGB border{ 0, 0, 0, 255 };
    hr = s->engine->TransferVideoFrame(surface, nullptr, &dst, &border);
    surface->Release();
    if (FAILED(hr)) {
        return nullptr;
    }

    s->d3d_context->CopyResource(s->staging_tex[0], s->render_tex);

    D3D11_MAPPED_SUBRESOURCE mapped{};
    hr = s->d3d_context->Map(s->staging_tex[0], 0, D3D11_MAP_READ, 0, &mapped);
    if (FAILED(hr) || !mapped.pData) {
        return nullptr;
    }

    const jsize total_pixels = static_cast<jsize>(tw * th);
    jintArray result = env->NewIntArray(total_pixels);
    if (result) {
        jint* dst_ptr = env->GetIntArrayElements(result, nullptr);
        if (dst_ptr) {
            const uint8_t* src_bytes = static_cast<const uint8_t*>(mapped.pData);
            const size_t row_bytes = static_cast<size_t>(tw) * 4;
            if (mapped.RowPitch == row_bytes) {
                std::memcpy(dst_ptr, src_bytes, row_bytes * th);
            } else {
                for (UINT y = 0; y < th; ++y) {
                    std::memcpy(
                        dst_ptr + static_cast<size_t>(y) * tw,
                        src_bytes + static_cast<size_t>(y) * mapped.RowPitch,
                        row_bytes
                    );
                }
            }
            env->ReleaseIntArrayElements(result, dst_ptr, 0);
        }
    }

    s->d3d_context->Unmap(s->staging_tex[0], 0);

    if (result) {
        jint dims[2] = { static_cast<jint>(tw), static_cast<jint>(th) };
        env->SetIntArrayRegion(outDims2, 0, 2, dims);
    }
    return result;
}

// 零分配 + 双缓冲 Staging 纹理版帧拉取：直接将 BGRA_8888 像素写入 Kotlin 复用的 ByteArray。
// 返回值：1 = 写入新帧；0 = 当前无新帧或失败；-1 = dstBuf 长度不足（outDims2 已填入所需宽高）。
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvPollFrameInto(
    JNIEnv* env, jclass, jlong handle, jbyteArray dstBuf, jintArray outDims2
) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s || !outDims2 || env->GetArrayLength(outDims2) < 2) return 0;
    CoInitGuard co;
    std::lock_guard<std::mutex> lk(s->mu);
    if (!s->engine || !s->d3d_device || !s->d3d_context) return 0;

    LONGLONG pts = 0;
    if (s->engine->OnVideoStreamTick(&pts) != S_OK) {
        return 0;
    }

    DWORD nw = 0, nh = 0;
    if (FAILED(s->engine->GetNativeVideoSize(&nw, &nh)) || nw == 0 || nh == 0) {
        return 0;
    }

    UINT tw = static_cast<UINT>(nw);
    UINT th = static_cast<UINT>(nh);
    constexpr UINT MAX_W = 1280;
    if (tw > MAX_W) {
        th = static_cast<UINT>((static_cast<uint64_t>(th) * MAX_W) / tw);
        tw = MAX_W;
    }
    tw = (tw + 1) & ~1u;
    th = (th + 1) & ~1u;
    if (tw < 2 || th < 2) return 0;

    const size_t row_bytes = static_cast<size_t>(tw) * 4;
    const size_t total_bytes = row_bytes * th;
    if (!dstBuf || static_cast<size_t>(env->GetArrayLength(dstBuf)) < total_bytes) {
        jint dims[2] = { static_cast<jint>(tw), static_cast<jint>(th) };
        env->SetIntArrayRegion(outDims2, 0, 2, dims);
        return -1;
    }

    if (!s->ensure_textures(tw, th)) {
        return 0;
    }

    IDXGISurface* surface = nullptr;
    HRESULT hr = s->render_tex->QueryInterface(__uuidof(IDXGISurface), reinterpret_cast<void**>(&surface));
    if (FAILED(hr) || !surface) {
        return 0;
    }

    RECT dst{ 0, 0, static_cast<LONG>(tw), static_cast<LONG>(th) };
    MFARGB border{ 0, 0, 0, 255 };
    hr = s->engine->TransferVideoFrame(surface, nullptr, &dst, &border);
    surface->Release();
    if (FAILED(hr)) {
        return 0;
    }

    // 乒乓双缓冲：写本帧到 write_idx，同时读上一帧（已 DMA 就绪），首帧/Seek 后则直接读本帧
    const int widx = s->staging_write_idx;
    s->d3d_context->CopyResource(s->staging_tex[widx], s->render_tex);
    const int ridx = s->has_staged_frame ? (1 - widx) : widx;
    s->has_staged_frame = true;
    s->staging_write_idx = 1 - widx;

    D3D11_MAPPED_SUBRESOURCE mapped{};
    hr = s->d3d_context->Map(s->staging_tex[ridx], 0, D3D11_MAP_READ, 0, &mapped);
    if (FAILED(hr) || !mapped.pData) {
        return 0;
    }

    const uint8_t* src_bytes = static_cast<const uint8_t*>(mapped.pData);
    if (mapped.RowPitch == row_bytes) {
        env->SetByteArrayRegion(
            dstBuf, 0, static_cast<jsize>(total_bytes),
            reinterpret_cast<const jbyte*>(src_bytes)
        );
    } else {
        for (UINT y = 0; y < th; ++y) {
            env->SetByteArrayRegion(
                dstBuf, static_cast<jsize>(y * row_bytes), static_cast<jsize>(row_bytes),
                reinterpret_cast<const jbyte*>(src_bytes + static_cast<size_t>(y) * mapped.RowPitch)
            );
        }
    }

    s->d3d_context->Unmap(s->staging_tex[ridx], 0);

    jint dims[2] = { static_cast<jint>(tw), static_cast<jint>(th) };
    env->SetIntArrayRegion(outDims2, 0, 2, dims);
    return 1;
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvClose(JNIEnv*, jclass, jlong handle) {
    auto* s = reinterpret_cast<MvSession*>(handle);
    if (!s) return;
    CoInitGuard co;
    delete s;
}

JNIEXPORT jstring JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nMvLastError(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_err_mu);
    return env->NewStringUTF(g_last_error.c_str());
}

}  // extern "C"
