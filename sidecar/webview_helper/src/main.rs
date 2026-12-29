//! verify_helper.exe —— 酷狗 20028 二次安全验证的 WebView2 滑块窗口。
//!
//! ## 为什么存在（R15）
//!
//! 验证本质是腾讯 TCaptcha 滑块网页（v_type=23）。MD3 上游用 Android WebView
//! 内嵌完成；桌面插件宿主没有 WebView，原「浏览器 + 粘贴」兜底路径要求用户
//! 手动复制票据。本 helper 用 wry+tao 弹出**独立 WebView2 窗口**跑同一个
//! TCaptcha 页面，票据经 wry IPC 自动回流 helper、再以一行 JSON 写 stdout
//! 回给插件——插件自动提交并重试签到，用户无需粘贴。
//!
//! 可行性 spike（`_wry-spike/`）已验证：wry 0.53 + tao 0.34.8 在
//! x86_64-pc-windows-msvc 编译链接全通（webview2-com-sys 预编译库，无需
//! cl.exe），窗口创建/存活正常。
//!
//! ## 用法
//!
//! ```text
//! verify_helper.exe --txappid <appid> [--timeout <secs>]
//! ```
//!
//! ## stdout 协议（一行 JSON 后退出）
//!
//! - 成功：`{"ticket":"KGCodeTX|{...}"}`（ticket 值本身是 JSON，serde_json 转义）
//! - 超时 / 用户关窗 / 取消：`{"ticket":""}`，exit 0
//! - 启动失败（WebView2 运行时缺失等）：`{"error":"..."}`，exit 1
//! - 参数错误：`{"error":"..."}`，exit 2
//!
//! verifycode 契约与插件侧 `ui/WelfareVerify.kt` 的 buildCaptchaHtml 完全
//! 一致（`KGCodeTX|{"ticket":...,"randstr":...,"txappid":...}`），提交端是
//! 同一个 `/verify/user/info`，所以两条路径（helper 自动 / 浏览器手动粘贴）
//! 可共用插件侧同一个状态机。

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::json;
use tao::dpi::LogicalSize;
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoop};
use tao::window::WindowBuilder;
use wry::WebViewBuilder;

/// 窗口标题（用户可见）。
const WINDOW_TITLE: &str = "酷狗安全验证";

/// 超时夹紧下限（秒）：与插件侧 `clampHelperTimeout` 同规则。
const TIMEOUT_MIN: u64 = 30;
/// 超时夹紧上限（秒）。
const TIMEOUT_MAX: u64 = 600;

/// 页面模板。与插件侧 buildCaptchaHtml 同契约，唯一差异是成功后同时经 wry
/// IPC（`window.ipc.postMessage`）把票据回传 helper；textarea 仍保留——
/// 万一 IPC 异常，用户还能看到票据内容（退出后走插件兜底路径重做）。
/// `__TXAPPID__` 在启动时替换（白名单校验后内嵌）。
const PAGE_TEMPLATE: &str = r##"<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>酷狗安全验证</title>
  <style>
    * { margin: 0; padding: 0; box-sizing: border-box; }
    html, body { width: 100%; height: 100%; }
    body {
      display: flex; align-items: center; justify-content: center;
      background: #f7f8fa;
      font-family: -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif;
    }
    #captchaBox { width: 100%; height: 100%; display: flex; align-items: center; justify-content: center; }
    .tip { font-size: 15px; color: #555; text-align: center; padding: 16px; line-height: 1.6; }
    #out { display: none; padding: 24px; }
    #out .tip { padding: 0 0 16px 0; text-align: left; }
    #codeBox {
      width: 100%; height: 120px; font-family: monospace; font-size: 12px;
      padding: 10px; border: 1px solid #d0d3d8; border-radius: 8px; background: #fff;
    }
  </style>
</head>
<body>
  <div id="captchaBox"><div class="tip" id="tip">安全验证加载中…</div></div>
  <div id="out">
    <div class="tip">验证已通过，插件将自动继续。若长时间无响应，请复制下面的验证码并按插件提示操作。</div>
    <textarea id="codeBox" readonly></textarea>
  </div>
  <script>
    var TXAPPID = '__TXAPPID__';
    function showCode(verifycode) {
      document.getElementById('captchaBox').style.display = 'none';
      document.getElementById('out').style.display = 'block';
      document.getElementById('codeBox').value = verifycode;
      // 票据自动回流 helper（wry IPC）：插件拿到后会自动提交并重试签到
      if (window.ipc && window.ipc.postMessage) {
        window.ipc.postMessage(verifycode);
      }
    }
    function showTip(text) {
      document.getElementById('tip').textContent = text;
    }
    function loadScript(url, cb) {
      var s = document.createElement('script');
      s.src = url;
      s.onload = function () { cb(); };
      s.onerror = function () { cb(new Error('load failed')); };
      document.head.appendChild(s);
    }
    function start() {
      if (typeof TencentCaptcha === 'undefined') {
        showTip('验证组件加载失败，请检查网络后关闭窗口重试');
        return;
      }
      showTip('');
      try {
        var captcha = new TencentCaptcha(TXAPPID, function (res) {
          if (res.ret === 0) {
            // 验证通过：拼接酷狗要求的 verifycode（KGCodeTX 前缀 + JSON）
            var verifycode = 'KGCodeTX|' + JSON.stringify({
              ticket: res.ticket,
              randstr: res.randstr,
              txappid: TXAPPID,
            });
            showCode(verifycode);
          } else {
            showTip('验证未完成（已取消），可直接关闭窗口');
          }
        }, { type: '', showHeader: false, ready: function () {} });
        captcha.show();
      } catch (e) {
        showTip('验证组件初始化异常，请关闭窗口重试');
      }
    }
    loadScript('https://turing.captcha.qcloud.com/TCaptcha.js', function (err) {
      if (err) { showTip('验证组件加载失败（网络异常），请关闭窗口重试'); return; }
      start();
    });
  </script>
</body>
</html>
"##;

/// CLI 参数（解析为纯逻辑，单测覆盖）。
pub struct Args {
    pub txappid: String,
    pub timeout: Duration,
}

/// 超时夹紧（与插件侧 `clampHelperTimeout` 同规则：30..600 秒）。
pub fn clamp_timeout(secs: u64) -> u64 {
    secs.clamp(TIMEOUT_MIN, TIMEOUT_MAX)
}

/// 解析 `--txappid <v> [--timeout <secs>]`。参数顺序不敏感；未知参数报错。
pub fn parse_args(argv: &[String]) -> Result<Args, String> {
    let mut txappid: Option<String> = None;
    let mut timeout: Option<u64> = None;
    let mut i = 0;
    while i < argv.len() {
        match argv[i].as_str() {
            "--txappid" => {
                let v = argv.get(i + 1).ok_or("--txappid 缺少值")?;
                txappid = Some(v.clone());
                i += 2;
            }
            "--timeout" => {
                let v = argv.get(i + 1).ok_or("--timeout 缺少值")?;
                timeout = Some(v.parse::<u64>().map_err(|_| "--timeout 不是数字")?);
                i += 2;
            }
            other => return Err(format!("未知参数：{}", other)),
        }
    }
    let txappid = txappid.ok_or("缺少 --txappid")?;
    // txappid 白名单（与插件侧 safeTxappid 同规则）：它会被内嵌进页面 HTML
    let ok = txappid.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
        && !txappid.is_empty();
    if !ok {
        return Err("txappid 含非法字符".to_string());
    }
    Ok(Args {
        txappid,
        timeout: Duration::from_secs(clamp_timeout(timeout.unwrap_or(300))),
    })
}

/// stdout 一行 JSON（serde_json 处理嵌套引号转义）。
pub fn ticket_line(ticket: &str) -> String {
    json!({ "ticket": ticket }).to_string()
}

/// stdout 一行错误 JSON。
fn error_line(msg: &str) -> String {
    json!({ "error": msg }).to_string()
}

fn main() {
    let argv: Vec<String> = std::env::args().skip(1).collect();
    let args = match parse_args(&argv) {
        Ok(a) => a,
        Err(e) => {
            println!("{}", error_line(&e));
            std::process::exit(2);
        }
    };

    let exit_flag = Arc::new(AtomicBool::new(false));
    let printed = Arc::new(AtomicBool::new(false));
    let ticket: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));

    let el = EventLoop::new();
    let window = match WindowBuilder::new()
        .with_title(WINDOW_TITLE)
        .with_visible(true)
        .with_inner_size(LogicalSize::new(420.0, 540.0))
        .build(&el)
    {
        Ok(w) => w,
        Err(e) => {
            println!("{}", error_line(&format!("窗口创建失败：{}", e)));
            std::process::exit(1);
        }
    };

    let page = PAGE_TEMPLATE.replace("__TXAPPID__", &args.txappid);
    let ipc_ticket = Arc::clone(&ticket);
    let ipc_flag = Arc::clone(&exit_flag);
    let webview = match WebViewBuilder::new()
        .with_html(page)
        .with_ipc_handler(move |req| {
            // 页面 JS `window.ipc.postMessage(verifycode)` → 这里收到票据原文
            let body = req.body().trim().to_string();
            if !body.is_empty() {
                if let Ok(mut slot) = ipc_ticket.lock() {
                    *slot = Some(body);
                }
                ipc_flag.store(true, Ordering::Relaxed);
            }
        })
        .build(&window)
    {
        Ok(wv) => wv,
        Err(e) => {
            // WebView2 运行时缺失等：显式输出 error，让插件切兜底路径
            println!("{}", error_line(&format!("WebView2 初始化失败：{}", e)));
            std::process::exit(1);
        }
    };

    // 注意：tao 的 `EventLoop::run()` 返回 `!`（never）——必须把 `window` 与 `webview`
    // 移入闭包保持存活（旧代码 `if let Err(e) = webview` 直接消费并提前 drop 了 WebView！），
    // 且用 `printed` 守卫保证 stdout 严格只输出一行 JSON。
    let deadline = Instant::now() + args.timeout;
    el.run(move |event, _, control_flow| {
        let _keep_alive = (&window, &webview);
        let exiting = exit_flag.load(Ordering::Relaxed) // IPC 票据已到
            || Instant::now() >= deadline // 超时
            || matches!(
                event,
                Event::WindowEvent { event: WindowEvent::CloseRequested, .. }
                    | Event::WindowEvent { event: WindowEvent::Destroyed, .. }
            ); // 用户关窗 / 窗口销毁：视为取消
        if exiting {
            if !printed.swap(true, Ordering::SeqCst) {
                let got = ticket
                    .lock()
                    .ok()
                    .and_then(|s| s.clone())
                    .unwrap_or_default();
                println!("{}", ticket_line(&got));
                let _ = std::io::Write::flush(&mut std::io::stdout());
            }
            *control_flow = ControlFlow::Exit;
            return;
        }
        // 空闲时挂在 WaitUntil 上：每 200ms 醒一次检查 IPC 票据/超时
        let next = Instant::now() + Duration::from_millis(200);
        *control_flow = ControlFlow::WaitUntil(next.min(deadline));
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn argv(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn parse_args_reads_txappid_and_timeout() {
        let a = parse_args(&argv(&["--txappid", "1986032526", "--timeout", "120"])).unwrap();
        assert_eq!(a.txappid, "1986032526");
        assert_eq!(a.timeout, Duration::from_secs(120));
    }

    #[test]
    fn parse_args_clamps_timeout() {
        let a = parse_args(&argv(&["--txappid", "a", "--timeout", "5"])).unwrap();
        assert_eq!(a.timeout, Duration::from_secs(30));
        let b = parse_args(&argv(&["--txappid", "a", "--timeout", "99999"])).unwrap();
        assert_eq!(b.timeout, Duration::from_secs(600));
    }

    #[test]
    fn parse_args_default_timeout_300() {
        let a = parse_args(&argv(&["--txappid", "1986"])).unwrap();
        assert_eq!(a.timeout, Duration::from_secs(300));
    }

    #[test]
    fn parse_args_rejects_bad_input() {
        assert!(parse_args(&argv(&[])).is_err()); // 缺 txappid
        assert!(parse_args(&argv(&["--txappid"])).is_err()); // 缺值
        assert!(parse_args(&argv(&["--txappid", "<script>"])).is_err()); // 非法字符
        assert!(parse_args(&argv(&["--txappid", "a", "--timeout", "abc"])).is_err());
        assert!(parse_args(&argv(&["--bogus"])).is_err());
    }

    #[test]
    fn ticket_line_escapes_nested_json() {
        // 票据本身是 JSON：外层序列化必须转义内层双引号，插件侧 JsonLite 可还原
        let line = ticket_line("KGCodeTX|{\"ticket\":\"t\",\"randstr\":\"r\"}");
        assert!(line.contains("KGCodeTX|{\\\"ticket\\\""));
        let back: serde_json::Value = serde_json::from_str(&line).unwrap();
        assert_eq!(
            back["ticket"].as_str().unwrap(),
            "KGCodeTX|{\"ticket\":\"t\",\"randstr\":\"r\"}"
        );
    }

    #[test]
    fn page_template_contract() {
        // KGCodeTX 契约与插件侧 buildCaptchaHtml 一致
        assert!(PAGE_TEMPLATE.contains("turing.captcha.qcloud.com/TCaptcha.js"));
        assert!(PAGE_TEMPLATE.contains("KGCodeTX|"));
        assert!(PAGE_TEMPLATE.contains("ticket"));
        assert!(PAGE_TEMPLATE.contains("randstr"));
        assert!(PAGE_TEMPLATE.contains("textarea"));
        // IPC 自动回流入口
        assert!(PAGE_TEMPLATE.contains("window.ipc && window.ipc.postMessage"));
        assert!(PAGE_TEMPLATE.contains("__TXAPPID__"));
    }
}
