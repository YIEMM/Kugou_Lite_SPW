//! 统一播放上报与本地播放历史引擎（全链路下沉至 Rust 边车）。
//!
//! Kotlin / 宿主层只需把极简播放事件（`track_id`、`mixsongid`、`mxid`、`playing`、`delta_ms`、
//! `restart`、`threshold_sec` 以及歌曲展示元数据）推给 `/playback/report/event`（或停播时调
//! `/playback/report/flush`），本模块在 `< 1ms` 内更新状态机并派发到三条**完全独立**的后台工作线程：
//!
//! 1. **云端播放历史 + 本地播放历史合并（`kugou-history-worker`）**：
//!    - 累计真实播放 **满 3 秒（`MIN_HISTORY_MS = 3_000`）立即触发**（每段只触发一次，切歌不重复，单曲循环重开新段）：
//!      1) 立即写入本机按账号持久化的本地播放历史（`<data_dir>/local_play_history_<uid>.json`，最新在前、上限 200）；
//!      2) 立即入队待补传队列（`<data_dir>/play_history_pending_<uid>.json`，上限 200，按 `mxid+ot` 去重）并唤醒后台串行上传；
//!      3) 上传优先概念版 `youth::handle_playhistory_upload`，失败自动回退标准版 `extras::handle_playhistory_upload`，失败按 2s→4s→8s→15s 退避并保留原始 `ot`；
//!    - 读取 `/user/history` 首页时由 [merge_with_cloud_history] 把本地历史与云端历史实时去重合并，按 `ot` 降序返回，云端延迟或离线时也能秒现刚播的歌。
//! 2. **CSCC 真实播放事件（`kugou-cscc-worker`）**：
//!    - 新段首个 `playing` 采样发 `start`；
//!    - 播放期间仅累计真实播放毫秒；
//!    - 切歌 / 单曲循环重播 / `flush` 结账时核验 `accumulated_ms >= threshold_ms` 且 `uid` 一致，
//!      发一次 `end(mixsongid, actual_ms)`；**不做自动重试**；单曲循环/重播可再次上报。
//! 3. **30s 心跳听歌时长等级差量（`kugou-grade-worker`）**：
//!    - 仅已登录且在线播放时累计毫秒，每满 30s 记一块（`pending_diff_sec += 30`）并按 `uid` 落盘；
//!    - `pending_diff_sec >= 60` 时懒查询服务端 `d_sec` 基线并上报 `d_sec = synced + pending`, `diff_sec = pending`；
//!    - 严格 `status == 1 && error_code == 0` 才推进基线；连续 3 次失败自动重查服务端 `d_sec`（单调不减）并丢弃旧差量。

use crate::cache::now_epoch_secs;
use crate::modules::{c_str, extras, listen_report, q_cookie, q_num, q_str, user, youth, Ctx};
use crate::request::{BodyValue, ModuleResponse};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::mpsc::{self, Sender};
use std::sync::{Mutex, OnceLock};
use std::thread;

/// 播放历史触发阈值：真实播放满 3 秒立即落本地历史并上传云端。
const MIN_HISTORY_MS: u64 = 3_000;
const HISTORY_PENDING_MAX: usize = 200;
const LOCAL_HISTORY_MAX: usize = 200;
const GRADE_CHUNK_SEC: u64 = 30;
const GRADE_REPORT_THRESHOLD_SEC: u64 = 60;
const GRADE_MAX_CONSECUTIVE_FAILURES: u32 = 3;

// ---------------------------------------------------------------------------
// 公共结构体与持久化格式
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
struct HistoryPendingItem {
    track_id: String,
    mxid: String,
    ot_sec: i64,
    played_ms: u64,
}

/// 本地播放历史条目（用于与云端 `/user/history` 首页实时合并，防止云端延迟）。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct LocalHistoryItem {
    pub mxid: String,
    pub mixsongid: String,
    pub hash: String,
    pub title: String,
    pub singer: String,
    pub album_name: String,
    pub album_id: String,
    pub cover: String,
    pub duration_sec: u64,
    pub ot_sec: i64,
}

impl LocalHistoryItem {
    /// 转为与酷狗 `/user/history` `data.songs[]` 100% 兼容的 JSON 对象。
    fn to_history_song_json(&self) -> Value {
        let mxid_val = self
            .mxid
            .parse::<i64>()
            .map(|n| json!(n))
            .unwrap_or_else(|_| json!(self.mxid));
        json!({
            "mxid": mxid_val,
            "ot": self.ot_sec,
            "local_merged": true,
            "info": {
                "name": self.title,
                "songname": self.title,
                "singername": self.singer,
                "author_name": self.singer,
                "hash": self.hash,
                "timelen": self.duration_sec.saturating_mul(1000),
                "time_length": self.duration_sec,
                "cover": self.cover,
                "sizable_cover": self.cover,
                "album_name": self.album_name,
                "album_id": self.album_id,
                "album_audio_id": self.mxid,
                "mixsongid": if self.mixsongid.is_empty() { &self.mxid } else { &self.mixsongid },
                "file_size": 0,
                "pay_type": 0,
            }
        })
    }

    fn dedup_key(&self) -> String {
        if !self.mxid.is_empty() {
            format!("mx:{}", self.mxid)
        } else if !self.hash.is_empty() {
            format!("h:{}", self.hash.to_ascii_uppercase())
        } else {
            format!("t:{}|{}", self.title, self.singer)
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
struct GradePersistState {
    synced_dsec: i64,
    pending_diff_sec: u64,
}

#[derive(Debug, Clone)]
struct CsccSegment {
    track_id: String,
    mixsongid: String,
    uid: String,
    accumulated_ms: u64,
    started: bool,
    threshold_sec: u64,
}

#[derive(Debug, Clone)]
struct HistorySegment {
    track_id: String,
    mxid: String,
    mixsongid: String,
    hash: String,
    title: String,
    singer: String,
    album_name: String,
    album_id: String,
    cover: String,
    duration_sec: u64,
    ot_sec: i64,
    uid: String,
    accumulated_ms: u64,
    /// 本段是否已在满 3s 时触发过本地记录 + 云端入队上传（防同段重复触发）。
    triggered: bool,
}

// ---------------------------------------------------------------------------
// 三条独立后台工作通道的任务类型
// ---------------------------------------------------------------------------

enum CsccJob {
    Start {
        mixsongid: String,
        cookie: Value,
        ip: String,
    },
    End {
        mixsongid: String,
        duration_ms: u64,
        cookie: Value,
        ip: String,
    },
}

enum HistoryJob {
    Drain {
        uid: String,
        cookie: Value,
        ip: String,
    },
}

enum GradeJob {
    Sync {
        uid: String,
        cookie: Value,
        ip: String,
    },
}

// ---------------------------------------------------------------------------
// 状态机（纯内存快速状态，HTTP 线程只拿微秒级锁）
// ---------------------------------------------------------------------------

#[derive(Default)]
struct CsccState {
    current: Option<CsccSegment>,
    skipped: HashSet<String>,
}

#[derive(Default)]
struct HistoryState {
    current: Option<HistorySegment>,
    loaded_uid: Option<String>,
    pending: VecDeque<HistoryPendingItem>,
    local_history: Vec<LocalHistoryItem>,
    consecutive_failures: u32,
    next_attempt_at_ms: i64,
}

struct GradeState {
    loaded_uid: Option<String>,
    /// -1 表示尚未向服务端查询基线
    synced_dsec: i64,
    pending_diff_sec: u64,
    remainder_ms: u64,
    consecutive_failures: u32,
}

impl Default for GradeState {
    fn default() -> Self {
        Self {
            loaded_uid: None,
            synced_dsec: -1,
            pending_diff_sec: 0,
            remainder_ms: 0,
            consecutive_failures: 0,
        }
    }
}

#[derive(Default, Clone)]
struct LastAuthSnapshot {
    uid: String,
    cookie: Value,
    ip: String,
}

struct PlaybackReportHub {
    cscc: Mutex<CsccState>,
    history: Mutex<HistoryState>,
    grade: Mutex<GradeState>,
    last_auth: Mutex<LastAuthSnapshot>,
    cscc_tx: Sender<CsccJob>,
    history_tx: Sender<HistoryJob>,
    grade_tx: Sender<GradeJob>,
}

static HUB: OnceLock<PlaybackReportHub> = OnceLock::new();

fn hub() -> &'static PlaybackReportHub {
    HUB.get_or_init(|| {
        let (cscc_tx, cscc_rx) = mpsc::channel::<CsccJob>();
        let (history_tx, history_rx) = mpsc::channel::<HistoryJob>();
        let (grade_tx, grade_rx) = mpsc::channel::<GradeJob>();

        // 独立线程 1：CSCC 真实播放事件（start / end，不重试）
        let _ = thread::Builder::new()
            .name("kugou-cscc-worker".into())
            .spawn(move || {
                while let Ok(job) = cscc_rx.recv() {
                    run_cscc_job(job);
                }
            });

        // 独立线程 2：播放历史持久化队列串行补传（概念版优先，失败回退标准版）
        let _ = thread::Builder::new()
            .name("kugou-history-worker".into())
            .spawn(move || {
                while let Ok(job) = history_rx.recv() {
                    match job {
                        HistoryJob::Drain { uid, cookie, ip } => {
                            drain_history_queue(&uid, &cookie, &ip);
                        }
                    }
                }
            });

        // 独立线程 3：30s 心跳听歌时长等级差量上报 + 3 连败服务端重同步
        let _ = thread::Builder::new()
            .name("kugou-grade-worker".into())
            .spawn(move || {
                while let Ok(job) = grade_rx.recv() {
                    match job {
                        GradeJob::Sync { uid, cookie, ip } => {
                            sync_grade_duration(&uid, &cookie, &ip);
                        }
                    }
                }
            });

        PlaybackReportHub {
            cscc: Mutex::new(CsccState::default()),
            history: Mutex::new(HistoryState::default()),
            grade: Mutex::new(GradeState::default()),
            last_auth: Mutex::new(LastAuthSnapshot::default()),
            cscc_tx,
            history_tx,
            grade_tx,
        }
    })
}

// ---------------------------------------------------------------------------
// HTTP 入口：/playback/report/event 与 /playback/report/flush
// ---------------------------------------------------------------------------

pub fn handle_event(q: &Value, ctx: &Ctx) -> Result<ModuleResponse, ModuleResponse> {
    let h = hub();
    let track_id = q_str(q, "track_id", "");
    let mixsongid = q_str(q, "mixsongid", "");
    let mxid = q_str(q, "mxid", "");
    let playing = q_bool(q, "playing", false);
    let delta_ms = q_num(q, "delta_ms", 0).max(0) as u64;
    let restart = q_bool(q, "restart", false);
    let threshold_sec = q_num(q, "threshold_sec", 15).max(0) as u64;

    // 歌曲元数据（用于满 3s 时立即写入本地播放历史）
    let hash = q_str(q, "hash", "");
    let title = q_str(q, "title", "");
    let singer = q_str(q, "singer", "");
    let album_name = q_str(q, "album_name", "");
    let album_id = q_str(q, "album_id", "");
    let cover = q_str(q, "cover", "");
    let duration_sec = q_num(q, "duration_sec", 0).max(0) as u64;

    let cookie = q_cookie(q);
    let uid = extract_uid(q);
    let ip = ctx.ip.clone();

    if !uid.is_empty() {
        if let Ok(mut snap) = h.last_auth.lock() {
            snap.uid = uid.clone();
            snap.cookie = cookie.clone();
            snap.ip = ip.clone();
        }
    }

    let now_ms = (now_epoch_secs() * 1000.0) as i64;
    let now_sec = now_ms / 1000;

    // 1) CSCC 状态机更新（切歌/重播结账，不重试）
    if !track_id.is_empty() {
        let cscc_jobs = on_cscc_sample(
            &h.cscc,
            &track_id,
            &mixsongid,
            &uid,
            playing,
            delta_ms,
            restart,
            threshold_sec,
            &cookie,
            &ip,
        );
        for job in cscc_jobs {
            let _ = h.cscc_tx.send(job);
        }
    }

    // 2) 播放历史状态机更新（满 3s 立即落本地历史并立即上传云端）
    if !track_id.is_empty() {
        let meta = SongMeta {
            mixsongid: &mixsongid,
            hash: &hash,
            title: &title,
            singer: &singer,
            album_name: &album_name,
            album_id: &album_id,
            cover: &cover,
            duration_sec,
        };
        let should_drain = on_history_sample(
            &h.history,
            data_dir_path().as_deref(),
            &track_id,
            &mxid,
            &uid,
            playing,
            delta_ms,
            restart,
            now_sec,
            now_ms,
            &meta,
        );
        if should_drain {
            let _ = h.history_tx.send(HistoryJob::Drain {
                uid: uid.clone(),
                cookie: cookie.clone(),
                ip: ip.clone(),
            });
        }
    }

    // 3) 30s 心跳听歌时长等级状态机（仅登录且在线播放累计，满 60s 上报）
    if playing && delta_ms > 0 && !uid.is_empty() {
        let should_sync = on_grade_sample(&h.grade, data_dir_path().as_deref(), &uid, delta_ms);
        if should_sync {
            let _ = h.grade_tx.send(GradeJob::Sync {
                uid: uid.clone(),
                cookie: cookie.clone(),
                ip: ip.clone(),
            });
        }
    }

    Ok(ok_json(json!({ "status": 1, "error_code": 0 })))
}

pub fn handle_flush(q: &Value, ctx: &Ctx) -> Result<ModuleResponse, ModuleResponse> {
    let cookie = q_cookie(q);
    let uid = extract_uid(q);
    flush_internal(&uid, &cookie, &ctx.ip);
    Ok(ok_json(json!({ "status": 1, "error_code": 0 })))
}

pub fn flush_on_stop() {
    let Some(h) = HUB.get() else {
        return;
    };
    let snap = h
        .last_auth
        .lock()
        .map(|s| s.clone())
        .unwrap_or_default();
    flush_internal(&snap.uid, &snap.cookie, &snap.ip);
}

fn flush_internal(uid: &str, cookie: &Value, ip: &str) {
    let h = hub();
    let now_ms = (now_epoch_secs() * 1000.0) as i64;

    if let Ok(mut st) = h.cscc.lock() {
        if let Some(job) = settle_cscc_locked(&mut st, uid, cookie, ip) {
            let _ = h.cscc_tx.send(job);
        }
    }

    let should_drain = {
        if let Ok(mut st) = h.history.lock() {
            let dir = data_dir_path();
            ensure_history_loaded_locked(&mut st, uid, dir.as_deref());
            if let Some(seg) = st.current.take() {
                if !seg.triggered && seg.accumulated_ms >= MIN_HISTORY_MS && seg.uid == uid {
                    commit_history_segment_locked(&mut st, &seg, uid, dir.as_deref());
                }
            }
            !st.pending.is_empty() && now_ms >= st.next_attempt_at_ms
        } else {
            false
        }
    };
    if should_drain {
        let _ = h.history_tx.send(HistoryJob::Drain {
            uid: uid.to_string(),
            cookie: cookie.clone(),
            ip: ip.to_string(),
        });
    }

    if !uid.is_empty() {
        let should_sync = if let Ok(mut st) = h.grade.lock() {
            let dir = data_dir_path();
            switch_grade_user_locked(&mut st, uid, dir.as_deref());
            save_grade_locked(&st, uid, dir.as_deref());
            st.pending_diff_sec >= GRADE_REPORT_THRESHOLD_SEC
        } else {
            false
        };
        if should_sync {
            let _ = h.grade_tx.send(GradeJob::Sync {
                uid: uid.to_string(),
                cookie: cookie.clone(),
                ip: ip.to_string(),
            });
        }
    }
}

// ---------------------------------------------------------------------------
// 本地播放历史 + 云端播放历史合并（供 user::handle_history 首页调用）
// ---------------------------------------------------------------------------

/// 将当前账号的本地播放历史与云端 `/user/history` 首页响应合并去重并按 `ot` 降序排列。
///
/// - 云端成功返回时：按 `mxid` / `hash` 去重，同一首歌取较新的 `ot`（保留云端更全的 `info`），
///   云端尚未索引的本地刚播曲目直接置顶合并；
/// - 云端失败/超时时：若本地有历史记录，降级返回本地历史，避免界面空白或报错。
pub fn merge_with_cloud_history(
    uid: &str,
    cloud_res: Result<ModuleResponse, ModuleResponse>,
) -> Result<ModuleResponse, ModuleResponse> {
    let local_items = load_local_history_snapshot(uid, data_dir_path().as_deref());
    if local_items.is_empty() {
        return cloud_res;
    }

    match cloud_res {
        Ok(res) => {
            let mut root = res.body.to_json();
            let merged_ok = merge_local_into_cloud_json(&mut root, &local_items);
            if merged_ok {
                Ok(ModuleResponse {
                    status: res.status,
                    body: BodyValue::Json(root),
                    cookie: res.cookie,
                    headers: res.headers,
                })
            } else {
                Ok(res)
            }
        }
        Err(_) => {
            // 云端慢/超时/异常时，直接用本地历史兜底返回首页
            let songs: Vec<Value> = local_items
                .iter()
                .map(|x| x.to_history_song_json())
                .collect();
            Ok(ok_json(json!({
                "status": 1,
                "error_code": 0,
                "data": {
                    "songs": songs,
                    "bp": "",
                }
            })))
        }
    }
}

fn load_local_history_snapshot(uid: &str, dir: Option<&Path>) -> Vec<LocalHistoryItem> {
    let h = hub();
    if let Ok(mut st) = h.history.lock() {
        ensure_history_loaded_locked(&mut st, uid, dir);
        return st.local_history.clone();
    }
    Vec::new()
}

fn merge_local_into_cloud_json(root: &mut Value, local_items: &[LocalHistoryItem]) -> bool {
    let Some(root_obj) = root.as_object_mut() else {
        return false;
    };
    let status = root_obj.get("status").and_then(|v| v.as_i64()).unwrap_or(0);
    let err = root_obj.get("error_code").and_then(|v| v.as_i64()).unwrap_or(0);
    if (status != 1 && status != 200) || err != 0 {
        return false;
    }
    let data_val = root_obj
        .entry("data".to_string())
        .or_insert_with(|| Value::Object(Map::new()));
    let Some(data_obj) = data_val.as_object_mut() else {
        return false;
    };
    let cloud_songs = data_obj
        .get("songs")
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default();

    let merged = merge_song_lists(&cloud_songs, local_items);
    data_obj.insert("songs".to_string(), Value::Array(merged));
    true
}

fn merge_song_lists(cloud_songs: &[Value], local_items: &[LocalHistoryItem]) -> Vec<Value> {
    // key -> (ot, Value)
    let mut by_key: HashMap<String, (i64, Value)> = HashMap::new();
    let mut order_keys: Vec<String> = Vec::new();

    for (idx, item) in cloud_songs.iter().enumerate() {
        let ot = item.get("ot").and_then(val_to_i64).unwrap_or(0);
        let key = cloud_song_dedup_key(item).unwrap_or_else(|| format!("cloud_idx_{idx}"));
        if let Some((existing_ot, existing_val)) = by_key.get_mut(&key) {
            if ot > *existing_ot {
                *existing_ot = ot;
                *existing_val = item.clone();
            }
        } else {
            order_keys.push(key.clone());
            by_key.insert(key, (ot, item.clone()));
        }
    }

    for local in local_items {
        if local.title.is_empty() && local.hash.is_empty() && local.mxid.is_empty() {
            continue;
        }
        let key = local.dedup_key();
        // 也按 hash 匹配云端可能只带 hash 或不同 mxid 的同曲
        let hash_key = if !local.hash.is_empty() {
            Some(format!("h:{}", local.hash.to_ascii_uppercase()))
        } else {
            None
        };
        let matched_key = if by_key.contains_key(&key) {
            Some(key.clone())
        } else if let Some(ref hk) = hash_key {
            if by_key.contains_key(hk) {
                Some(hk.clone())
            } else {
                // 线性查云端同 hash 条目（云端条目通常 <= 100，极快）
                let upper_hash = local.hash.to_ascii_uppercase();
                by_key.iter().find_map(|(k, (_, v))| {
                    let ch = v
                        .get("info")
                        .and_then(|i| i.get("hash"))
                        .and_then(|h| h.as_str())
                        .unwrap_or("");
                    if !ch.is_empty() && ch.eq_ignore_ascii_case(&upper_hash) {
                        Some(k.clone())
                    } else {
                        None
                    }
                })
            }
        } else {
            None
        };

        if let Some(mk) = matched_key {
            if let Some((existing_ot, existing_val)) = by_key.get_mut(&mk) {
                if local.ot_sec > *existing_ot {
                    *existing_ot = local.ot_sec;
                    if let Some(obj) = existing_val.as_object_mut() {
                        obj.insert("ot".to_string(), json!(local.ot_sec));
                    }
                }
            }
        } else {
            order_keys.push(key.clone());
            by_key.insert(key, (local.ot_sec, local.to_history_song_json()));
        }
    }

    let mut combined: Vec<(i64, Value)> = order_keys
        .into_iter()
        .filter_map(|k| by_key.remove(&k))
        .collect();
    // 按 ot 降序排列（最新播放排最前）
    combined.sort_by(|a, b| b.0.cmp(&a.0));
    combined.into_iter().map(|(_, v)| v).collect()
}

fn cloud_song_dedup_key(item: &Value) -> Option<String> {
    let mx = item
        .get("mxid")
        .and_then(val_to_string_nonempty)
        .or_else(|| {
            item.get("info")
                .and_then(|i| i.get("album_audio_id").or_else(|| i.get("mixsongid")))
                .and_then(val_to_string_nonempty)
        });
    if let Some(m) = mx {
        return Some(format!("mx:{m}"));
    }
    let hash = item
        .get("info")
        .and_then(|i| i.get("hash"))
        .and_then(|h| h.as_str())
        .map(|s| s.trim())
        .filter(|s| !s.is_empty());
    hash.map(|h| format!("h:{}", h.to_ascii_uppercase()))
}

// ---------------------------------------------------------------------------
// 链路 1：CSCC 状态机与后台执行
// ---------------------------------------------------------------------------

#[allow(clippy::too_many_arguments)]
fn on_cscc_sample(
    cscc_lock: &Mutex<CsccState>,
    track_id: &str,
    mixsongid: &str,
    uid: &str,
    playing: bool,
    delta_ms: u64,
    restart: bool,
    threshold_sec: u64,
    cookie: &Value,
    ip: &str,
) -> Vec<CsccJob> {
    let mut jobs = Vec::new();
    let Ok(mut st) = cscc_lock.lock() else {
        return jobs;
    };

    if threshold_sec == 0 {
        st.current = None;
        return jobs;
    }

    let switching = st
        .current
        .as_ref()
        .is_some_and(|c| c.track_id != track_id || restart);
    if switching {
        if let Some(end_job) = settle_cscc_locked(&mut st, uid, cookie, ip) {
            jobs.push(end_job);
        }
    }

    let valid_mix = is_digits(mixsongid);
    if !valid_mix {
        st.skipped.insert(track_id.to_string());
        return jobs;
    }
    if st.skipped.contains(track_id) {
        return jobs;
    }

    if st.current.is_none() {
        if !playing {
            return jobs;
        }
        st.current = Some(CsccSegment {
            track_id: track_id.to_string(),
            mixsongid: mixsongid.to_string(),
            uid: uid.to_string(),
            accumulated_ms: 0,
            started: false,
            threshold_sec,
        });
    }

    if playing {
        if let Some(seg) = st.current.as_mut() {
            if !seg.started {
                seg.started = true;
                jobs.push(CsccJob::Start {
                    mixsongid: seg.mixsongid.clone(),
                    cookie: cookie.clone(),
                    ip: ip.to_string(),
                });
            }
            seg.accumulated_ms = seg.accumulated_ms.saturating_add(delta_ms);
        }
    }

    jobs
}

fn settle_cscc_locked(
    st: &mut CsccState,
    current_uid: &str,
    cookie: &Value,
    ip: &str,
) -> Option<CsccJob> {
    let seg = st.current.take()?;
    if seg.threshold_sec == 0 {
        return None;
    }
    let min_ms = seg.threshold_sec.saturating_mul(1000);
    if seg.accumulated_ms < min_ms {
        return None;
    }
    if seg.uid != current_uid {
        return None;
    }
    Some(CsccJob::End {
        mixsongid: seg.mixsongid,
        duration_ms: seg.accumulated_ms,
        cookie: cookie.clone(),
        ip: ip.to_string(),
    })
}

fn run_cscc_job(job: CsccJob) {
    match job {
        CsccJob::Start {
            mixsongid,
            cookie,
            ip,
        } => {
            let q = json!({
                "mixsongid": mixsongid,
                "event": "start",
                "cookie": cookie,
            });
            let ctx = Ctx {
                ip,
                body_bytes: None,
            };
            let res = listen_report::handle_listen_report(&q, &ctx);
            eprintln!(
                "[playback-report][cscc] start mixsongid={} ok={}",
                mixsongid,
                res.is_ok()
            );
        }
        CsccJob::End {
            mixsongid,
            duration_ms,
            cookie,
            ip,
        } => {
            let q = json!({
                "mixsongid": mixsongid,
                "event": "end",
                "duration": duration_ms,
                "state": "完整播放",
                "cookie": cookie,
            });
            let ctx = Ctx {
                ip,
                body_bytes: None,
            };
            let res = listen_report::handle_listen_report(&q, &ctx);
            eprintln!(
                "[playback-report][cscc] end mixsongid={} duration_ms={} ok={}",
                mixsongid,
                duration_ms,
                res.is_ok()
            );
        }
    }
}

// ---------------------------------------------------------------------------
// 链路 2：播放历史（满 3s 立即落本地 + 立即上传云端，概念版优先 → 标准版回退）
// ---------------------------------------------------------------------------

struct SongMeta<'a> {
    mixsongid: &'a str,
    hash: &'a str,
    title: &'a str,
    singer: &'a str,
    album_name: &'a str,
    album_id: &'a str,
    cover: &'a str,
    duration_sec: u64,
}

#[allow(clippy::too_many_arguments)]
fn on_history_sample(
    history_lock: &Mutex<HistoryState>,
    dir: Option<&Path>,
    track_id: &str,
    mxid: &str,
    uid: &str,
    playing: bool,
    delta_ms: u64,
    restart: bool,
    now_sec: i64,
    now_ms: i64,
    meta: &SongMeta<'_>,
) -> bool {
    let Ok(mut st) = history_lock.lock() else {
        return false;
    };
    ensure_history_loaded_locked(&mut st, uid, dir);

    let switching = st
        .current
        .as_ref()
        .is_some_and(|c| c.track_id != track_id || restart);
    if switching {
        if let Some(prev) = st.current.take() {
            // 兜底：若切歌前恰满 3s 还未提交，则补提交一次
            if !prev.triggered && prev.accumulated_ms >= MIN_HISTORY_MS && prev.uid == uid {
                commit_history_segment_locked(&mut st, &prev, uid, dir);
            }
        }
    }

    if st.current.is_none() && playing && (is_digits(mxid) || !meta.hash.is_empty()) {
        st.current = Some(HistorySegment {
            track_id: track_id.to_string(),
            mxid: mxid.to_string(),
            mixsongid: meta.mixsongid.to_string(),
            hash: meta.hash.to_string(),
            title: meta.title.to_string(),
            singer: meta.singer.to_string(),
            album_name: meta.album_name.to_string(),
            album_id: meta.album_id.to_string(),
            cover: meta.cover.to_string(),
            duration_sec: meta.duration_sec,
            ot_sec: now_sec,
            uid: uid.to_string(),
            accumulated_ms: 0,
            triggered: false,
        });
    }

    if playing && delta_ms > 0 {
        let ready_to_commit = if let Some(seg) = st.current.as_mut() {
            if seg.track_id == track_id {
                seg.accumulated_ms = seg.accumulated_ms.saturating_add(delta_ms);
                // 补齐后续采样可能刚拿到的元数据
                if seg.title.is_empty() && !meta.title.is_empty() {
                    seg.title = meta.title.to_string();
                }
                if seg.singer.is_empty() && !meta.singer.is_empty() {
                    seg.singer = meta.singer.to_string();
                }
                if seg.cover.is_empty() && !meta.cover.is_empty() {
                    seg.cover = meta.cover.to_string();
                }
                if !seg.triggered && seg.accumulated_ms >= MIN_HISTORY_MS && seg.uid == uid {
                    seg.triggered = true;
                    Some(seg.clone())
                } else {
                    None
                }
            } else {
                None
            }
        } else {
            None
        };

        // 满 3 秒立即落本地历史 + 立即入队触发云端上传！
        if let Some(seg) = ready_to_commit {
            commit_history_segment_locked(&mut st, &seg, uid, dir);
        }
    }

    !st.pending.is_empty() && now_ms >= st.next_attempt_at_ms
}

fn commit_history_segment_locked(
    st: &mut HistoryState,
    seg: &HistorySegment,
    uid: &str,
    dir: Option<&Path>,
) {
    // 1) 立即写入本地播放历史（供 /user/history 首页秒级合并展示）
    if !seg.title.is_empty() || !seg.hash.is_empty() || !seg.mxid.is_empty() {
        record_local_history_locked(
            st,
            LocalHistoryItem {
                mxid: seg.mxid.clone(),
                mixsongid: seg.mixsongid.clone(),
                hash: seg.hash.clone(),
                title: seg.title.clone(),
                singer: seg.singer.clone(),
                album_name: seg.album_name.clone(),
                album_id: seg.album_id.clone(),
                cover: seg.cover.clone(),
                duration_sec: seg.duration_sec,
                ot_sec: seg.ot_sec,
            },
            uid,
            dir,
        );
    }

    // 2) 若有纯数字 mxid，立即入队等待后台串行上传云端
    if is_digits(&seg.mxid) {
        enqueue_history_locked(
            st,
            HistoryPendingItem {
                track_id: seg.track_id.clone(),
                mxid: seg.mxid.clone(),
                ot_sec: seg.ot_sec,
                played_ms: seg.accumulated_ms,
            },
            uid,
            dir,
        );
    }
}

fn record_local_history_locked(
    st: &mut HistoryState,
    item: LocalHistoryItem,
    uid: &str,
    dir: Option<&Path>,
) {
    let key = item.dedup_key();
    st.local_history.retain(|x| x.dedup_key() != key);
    st.local_history.insert(0, item);
    if st.local_history.len() > LOCAL_HISTORY_MAX {
        st.local_history.truncate(LOCAL_HISTORY_MAX);
    }
    save_local_history_locked(st, uid, dir);
}

fn drain_history_queue(uid: &str, cookie: &Value, ip: &str) {
    let h = hub();
    let dir = data_dir_path();
    loop {
        let now_ms = (now_epoch_secs() * 1000.0) as i64;
        let head = {
            let Ok(mut st) = h.history.lock() else {
                return;
            };
            ensure_history_loaded_locked(&mut st, uid, dir.as_deref());
            if st.pending.is_empty() || now_ms < st.next_attempt_at_ms {
                return;
            }
            st.pending.front().cloned()
        };
        let Some(item) = head else {
            return;
        };

        let ok = upload_history_item_with_fallback(&item, cookie, ip);
        let Ok(mut st) = h.history.lock() else {
            return;
        };
        ensure_history_loaded_locked(&mut st, uid, dir.as_deref());
        if ok {
            if st.pending.front() == Some(&item) {
                st.pending.pop_front();
            } else if let Some(pos) = st.pending.iter().position(|x| x == &item) {
                st.pending.remove(pos);
            }
            st.consecutive_failures = 0;
            st.next_attempt_at_ms = 0;
            save_history_locked(&st, uid, dir.as_deref());
            eprintln!(
                "[playback-report][history] uploaded mxid={} ot={} remaining={}",
                item.mxid,
                item.ot_sec,
                st.pending.len()
            );
        } else {
            st.consecutive_failures = st.consecutive_failures.saturating_add(1);
            let backoff = backoff_ms(st.consecutive_failures);
            st.next_attempt_at_ms = (now_epoch_secs() * 1000.0) as i64 + backoff;
            eprintln!(
                "[playback-report][history] upload failed mxid={} ot={} backoff_ms={}",
                item.mxid, item.ot_sec, backoff
            );
            return;
        }
    }
}

fn upload_history_item_with_fallback(item: &HistoryPendingItem, cookie: &Value, ip: &str) -> bool {
    let q = json!({
        "mxid": item.mxid,
        "time": item.ot_sec,
        "pc": 1,
        "op": 1,
        "cookie": cookie,
    });
    let ctx = Ctx {
        ip: ip.to_string(),
        body_bytes: None,
    };

    if let Ok(res) = youth::handle_playhistory_upload(&q, &ctx) {
        if is_history_biz_ok(&res) {
            return true;
        }
    }
    if let Ok(res) = extras::handle_playhistory_upload(&q, &ctx) {
        if is_history_biz_ok(&res) {
            return true;
        }
    }
    false
}

fn is_history_biz_ok(res: &ModuleResponse) -> bool {
    if res.status >= 400 {
        return false;
    }
    let v = res.body.to_json();
    let err_code = v.get("error_code").and_then(|x| x.as_i64()).unwrap_or(0);
    if err_code != 0 {
        return false;
    }
    let status = v.get("status").and_then(|x| x.as_i64());
    status.is_none() || status == Some(1) || status == Some(200)
}

fn enqueue_history_locked(
    st: &mut HistoryState,
    item: HistoryPendingItem,
    uid: &str,
    dir: Option<&Path>,
) {
    if let Some(existing) = st
        .pending
        .iter_mut()
        .find(|x| x.mxid == item.mxid && x.ot_sec == item.ot_sec)
    {
        *existing = item;
        save_history_locked(st, uid, dir);
        return;
    }
    while st.pending.len() >= HISTORY_PENDING_MAX {
        st.pending.pop_front();
    }
    st.pending.push_back(item);
    save_history_locked(st, uid, dir);
}

fn ensure_history_loaded_locked(st: &mut HistoryState, uid: &str, dir: Option<&Path>) {
    if st.loaded_uid.as_deref() == Some(uid) {
        return;
    }
    st.loaded_uid = Some(uid.to_string());
    st.pending.clear();
    st.local_history.clear();

    if let Some(path) = history_file_for(dir, uid) {
        if let Ok(text) = fs::read_to_string(&path) {
            if let Ok(items) = serde_json::from_str::<Vec<HistoryPendingItem>>(&text) {
                for item in items {
                    if st.pending.len() >= HISTORY_PENDING_MAX {
                        st.pending.pop_front();
                    }
                    if !st
                        .pending
                        .iter()
                        .any(|x| x.mxid == item.mxid && x.ot_sec == item.ot_sec)
                    {
                        st.pending.push_back(item);
                    }
                }
            }
        }
    }

    if let Some(path) = local_history_file_for(dir, uid) {
        if let Ok(text) = fs::read_to_string(&path) {
            if let Ok(mut items) = serde_json::from_str::<Vec<LocalHistoryItem>>(&text) {
                items.truncate(LOCAL_HISTORY_MAX);
                st.local_history = items;
            }
        }
    }
}

fn save_history_locked(st: &HistoryState, uid: &str, dir: Option<&Path>) {
    let Some(path) = history_file_for(dir, uid) else {
        return;
    };
    if st.pending.is_empty() {
        let _ = fs::remove_file(&path);
        return;
    }
    let items: Vec<&HistoryPendingItem> = st.pending.iter().collect();
    if let Ok(json_str) = serde_json::to_string(&items) {
        write_file_atomic(&path, &json_str);
    }
}

fn save_local_history_locked(st: &HistoryState, uid: &str, dir: Option<&Path>) {
    let Some(path) = local_history_file_for(dir, uid) else {
        return;
    };
    if st.local_history.is_empty() {
        let _ = fs::remove_file(&path);
        return;
    }
    if let Ok(json_str) = serde_json::to_string(&st.local_history) {
        write_file_atomic(&path, &json_str);
    }
}

fn history_file_for(dir: Option<&Path>, uid: &str) -> Option<PathBuf> {
    let base = dir?;
    Some(base.join(format!("play_history_pending_{}.json", sanitize_uid(uid))))
}

fn local_history_file_for(dir: Option<&Path>, uid: &str) -> Option<PathBuf> {
    let base = dir?;
    Some(base.join(format!("local_play_history_{}.json", sanitize_uid(uid))))
}

// ---------------------------------------------------------------------------
// 链路 3：30s 心跳听歌时长等级差量（/user/grade/info）
// ---------------------------------------------------------------------------

fn on_grade_sample(
    grade_lock: &Mutex<GradeState>,
    dir: Option<&Path>,
    uid: &str,
    delta_ms: u64,
) -> bool {
    let Ok(mut st) = grade_lock.lock() else {
        return false;
    };
    switch_grade_user_locked(&mut st, uid, dir);
    st.remainder_ms = st.remainder_ms.saturating_add(delta_ms);
    let chunk_ms = GRADE_CHUNK_SEC * 1000;
    if st.remainder_ms >= chunk_ms {
        let chunks = st.remainder_ms / chunk_ms;
        st.remainder_ms %= chunk_ms;
        st.pending_diff_sec = st
            .pending_diff_sec
            .saturating_add(chunks.saturating_mul(GRADE_CHUNK_SEC));
        save_grade_locked(&st, uid, dir);
    }
    st.pending_diff_sec >= GRADE_REPORT_THRESHOLD_SEC
}

fn sync_grade_duration(uid: &str, cookie: &Value, ip: &str) {
    let h = hub();
    let dir = data_dir_path();
    let ctx = Ctx {
        ip: ip.to_string(),
        body_bytes: None,
    };

    let need_init = {
        let Ok(mut st) = h.grade.lock() else {
            return;
        };
        switch_grade_user_locked(&mut st, uid, dir.as_deref());
        st.synced_dsec < 0
    };
    if need_init {
        match query_server_grade_dsec(cookie, &ctx) {
            Some(server_dsec) => {
                if let Ok(mut st) = h.grade.lock() {
                    if st.loaded_uid.as_deref() != Some(uid) {
                        return;
                    }
                    st.synced_dsec = server_dsec.max(0);
                    save_grade_locked(&st, uid, dir.as_deref());
                }
            }
            None => {
                handle_grade_failure(&h.grade, uid, dir.as_deref(), cookie, &ctx);
                return;
            }
        }
    }

    let snapshot = {
        let Ok(st) = h.grade.lock() else {
            return;
        };
        if st.loaded_uid.as_deref() != Some(uid)
            || st.synced_dsec < 0
            || st.pending_diff_sec < GRADE_REPORT_THRESHOLD_SEC
        {
            return;
        }
        let target_dsec = st.synced_dsec.saturating_add(st.pending_diff_sec as i64);
        (target_dsec, st.pending_diff_sec)
    };
    let (target_dsec, diff_sec) = snapshot;

    let ok = report_server_grade_duration(target_dsec, diff_sec, cookie, &ctx);
    if ok {
        if let Ok(mut st) = h.grade.lock() {
            if st.loaded_uid.as_deref() != Some(uid) {
                return;
            }
            st.synced_dsec = st.synced_dsec.max(target_dsec);
            st.pending_diff_sec = st.pending_diff_sec.saturating_sub(diff_sec);
            st.consecutive_failures = 0;
            save_grade_locked(&st, uid, dir.as_deref());
            eprintln!(
                "[playback-report][grade] reported d_sec={} diff_sec={}",
                st.synced_dsec, diff_sec
            );
        }
    } else {
        handle_grade_failure(&h.grade, uid, dir.as_deref(), cookie, &ctx);
    }
}

fn handle_grade_failure(
    grade_lock: &Mutex<GradeState>,
    uid: &str,
    dir: Option<&Path>,
    cookie: &Value,
    ctx: &Ctx,
) {
    let need_resync = {
        let Ok(mut st) = grade_lock.lock() else {
            return;
        };
        if st.loaded_uid.as_deref() != Some(uid) {
            return;
        }
        st.consecutive_failures = st.consecutive_failures.saturating_add(1);
        st.consecutive_failures >= GRADE_MAX_CONSECUTIVE_FAILURES
    };
    if !need_resync {
        return;
    }

    let server = query_server_grade_dsec(cookie, ctx);
    if let Ok(mut st) = grade_lock.lock() {
        if st.loaded_uid.as_deref() != Some(uid) {
            return;
        }
        if let Some(s) = server {
            st.synced_dsec = if st.synced_dsec < 0 {
                s.max(0)
            } else {
                st.synced_dsec.max(s)
            };
        }
        st.pending_diff_sec = 0;
        st.consecutive_failures = 0;
        save_grade_locked(&st, uid, dir);
        eprintln!(
            "[playback-report][grade] resynced after 3 failures d_sec={}",
            st.synced_dsec
        );
    }
}

fn query_server_grade_dsec(cookie: &Value, ctx: &Ctx) -> Option<i64> {
    let q = json!({
        "type": 1,
        "cookie": cookie,
    });
    let res = user::handle_grade_info(&q, ctx).ok()?;
    let v = res.body.to_json();
    let status = v.get("status").and_then(|x| x.as_i64()).unwrap_or(0);
    let err = v.get("error_code").and_then(|x| x.as_i64()).unwrap_or(0);
    if (status != 1 && status != 200) || err != 0 {
        return None;
    }
    let data = v.get("data").unwrap_or(&v);
    let d_sec = data
        .get("d_sec")
        .or_else(|| data.get("dSec"))
        .and_then(val_to_i64)
        .filter(|&x| x > 0);
    d_sec.or_else(|| data.get("duration").and_then(val_to_i64))
}

fn report_server_grade_duration(d_sec: i64, diff_sec: u64, cookie: &Value, ctx: &Ctx) -> bool {
    let q = json!({
        "type": 1,
        "d_sec": d_sec,
        "diff_sec": diff_sec,
        "y_type": 0,
        "m_type": 0,
        "cookie": cookie,
    });
    let Ok(res) = user::handle_grade_info(&q, ctx) else {
        return false;
    };
    let v = res.body.to_json();
    let status = v.get("status").and_then(|x| x.as_i64()).unwrap_or(0);
    let err = v.get("error_code").and_then(|x| x.as_i64()).unwrap_or(0);
    status == 1 && err == 0
}

fn switch_grade_user_locked(st: &mut GradeState, uid: &str, dir: Option<&Path>) {
    if st.loaded_uid.as_deref() == Some(uid) {
        return;
    }
    if let Some(prev_uid) = st.loaded_uid.clone() {
        save_grade_locked(st, &prev_uid, dir);
    }
    st.loaded_uid = Some(uid.to_string());
    st.synced_dsec = -1;
    st.pending_diff_sec = 0;
    st.remainder_ms = 0;
    st.consecutive_failures = 0;
    if let Some(path) = grade_file_for(dir, uid) {
        if let Ok(text) = fs::read_to_string(&path) {
            if let Ok(saved) = serde_json::from_str::<GradePersistState>(&text) {
                st.synced_dsec = saved.synced_dsec;
                st.pending_diff_sec = saved.pending_diff_sec;
            }
        }
    }
}

fn save_grade_locked(st: &GradeState, uid: &str, dir: Option<&Path>) {
    let Some(path) = grade_file_for(dir, uid) else {
        return;
    };
    let payload = GradePersistState {
        synced_dsec: st.synced_dsec,
        pending_diff_sec: st.pending_diff_sec,
    };
    if let Ok(json_str) = serde_json::to_string(&payload) {
        write_file_atomic(&path, &json_str);
    }
}

fn grade_file_for(dir: Option<&Path>, uid: &str) -> Option<PathBuf> {
    let base = dir?;
    Some(base.join(format!("listening_grade_{}.json", sanitize_uid(uid))))
}

// ---------------------------------------------------------------------------
// 工具函数
// ---------------------------------------------------------------------------

fn data_dir_path() -> Option<PathBuf> {
    crate::server::data_dir().map(PathBuf::from)
}

fn extract_uid(q: &Value) -> String {
    let p = q_str(q, "userid", "");
    if !p.trim().is_empty() {
        return p.trim().to_string();
    }
    c_str(q, "userid").trim().to_string()
}

fn q_bool(q: &Value, key: &str, default: bool) -> bool {
    match q.get(key) {
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_i64().unwrap_or(0) != 0,
        Some(Value::String(s)) => {
            matches!(s.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes")
        }
        _ => default,
    }
}

fn val_to_i64(v: &Value) -> Option<i64> {
    match v {
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        Value::String(s) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

fn val_to_string_nonempty(v: &Value) -> Option<String> {
    match v {
        Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_string()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

fn is_digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

fn sanitize_uid(uid: &str) -> String {
    let clean: String = uid
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .collect();
    if clean.is_empty() {
        "anon".to_string()
    } else {
        clean
    }
}

fn backoff_ms(consecutive_failures: u32) -> i64 {
    let shift = consecutive_failures.saturating_sub(1).min(4);
    (2000i64 << shift).min(15_000)
}

fn write_file_atomic(path: &Path, content: &str) {
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let tmp = path.with_extension("tmp");
    if fs::write(&tmp, content).is_ok() {
        if fs::rename(&tmp, path).is_err() {
            let _ = fs::write(path, content);
            let _ = fs::remove_file(&tmp);
        }
    }
}

fn ok_json(body: Value) -> ModuleResponse {
    ModuleResponse {
        status: 200,
        body: BodyValue::Json(body),
        cookie: Vec::new(),
        headers: HashMap::new(),
    }
}

// ---------------------------------------------------------------------------
// 单元测试（3s 立即上报 + 本地/云端历史合并 + CSCC + 30s 等级）
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    fn empty_meta() -> SongMeta<'static> {
        SongMeta {
            mixsongid: "999",
            hash: "HASH_A",
            title: "Song A",
            singer: "Singer A",
            album_name: "Album A",
            album_id: "10",
            cover: "https://example.com/a.jpg",
            duration_sec: 200,
        }
    }

    #[test]
    fn history_triggers_immediately_at_3s_and_writes_local_history() {
        let tmp = std::env::temp_dir().join(format!("kg_hist_3s_{}", now_epoch_secs() as u64));
        let _ = fs::remove_dir_all(&tmp);
        let hist = Mutex::new(HistoryState::default());
        let meta = empty_meta();

        // 2.9s 不触发
        assert!(!on_history_sample(&hist, Some(&tmp), "t1", "999", "u1", true, 2_900, false, 1000, 1_000_000, &meta));
        assert!(hist.lock().unwrap().pending.is_empty());
        assert!(hist.lock().unwrap().local_history.is_empty());

        // +100ms 满 3s 立即触发：同时入待上传队列 & 写本地历史
        assert!(on_history_sample(&hist, Some(&tmp), "t1", "999", "u1", true, 100, false, 1003, 1_003_000, &meta));
        assert_eq!(hist.lock().unwrap().pending.len(), 1);
        assert_eq!(hist.lock().unwrap().local_history.len(), 1);
        assert_eq!(hist.lock().unwrap().local_history[0].ot_sec, 1000);

        // 继续播放同段不重复入队
        on_history_sample(&hist, Some(&tmp), "t1", "999", "u1", true, 10_000, false, 1013, 1_013_000, &meta);
        assert_eq!(hist.lock().unwrap().pending.len(), 1);

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn merge_local_and_cloud_history_dedups_and_sorts_newest_first() {
        let cloud = vec![
            json!({
                "mxid": 100,
                "ot": 1000,
                "info": { "name": "Cloud Old", "singername": "S1", "hash": "H100", "album_audio_id": "100" }
            }),
            json!({
                "mxid": 200,
                "ot": 900,
                "info": { "name": "Cloud Only", "singername": "S2", "hash": "H200", "album_audio_id": "200" }
            }),
        ];
        let local = vec![
            // 云端尚未索引的新歌（ot=1200）→ 应置顶
            LocalHistoryItem {
                mxid: "300".into(),
                mixsongid: "300".into(),
                hash: "H300".into(),
                title: "Local Fresh".into(),
                singer: "S3".into(),
                album_name: "".into(),
                album_id: "".into(),
                cover: "".into(),
                duration_sec: 180,
                ot_sec: 1200,
            },
            // 与云端 100 重复，但本地刚重新播过（ot=1100 > 1000）→ 保留云端 info 并刷新 ot=1100
            LocalHistoryItem {
                mxid: "100".into(),
                mixsongid: "100".into(),
                hash: "H100".into(),
                title: "Local 100".into(),
                singer: "S1".into(),
                album_name: "".into(),
                album_id: "".into(),
                cover: "".into(),
                duration_sec: 180,
                ot_sec: 1100,
            },
        ];

        let merged = merge_song_lists(&cloud, &local);
        assert_eq!(merged.len(), 3);
        assert_eq!(merged[0]["ot"].as_i64(), Some(1200));
        assert_eq!(merged[0]["info"]["name"].as_str(), Some("Local Fresh"));
        assert_eq!(merged[1]["ot"].as_i64(), Some(1100));
        assert_eq!(merged[1]["info"]["name"].as_str(), Some("Cloud Old"));
        assert_eq!(merged[2]["ot"].as_i64(), Some(900));
    }

    #[test]
    fn cscc_settles_on_switch_and_supports_repeat_one() {
        let cscc = Mutex::new(CsccState::default());
        let ck = json!({});
        let j1 = on_cscc_sample(&cscc, "t1", "1001", "u1", true, 20_000, false, 15, &ck, "");
        assert_eq!(j1.len(), 1);
        assert!(matches!(j1[0], CsccJob::Start { .. }));

        let j2 = on_cscc_sample(&cscc, "t1", "1001", "u1", true, 0, true, 15, &ck, "");
        assert_eq!(j2.len(), 2);
        assert!(matches!(j2[0], CsccJob::End { duration_ms: 20_000, .. }));
        assert!(matches!(j2[1], CsccJob::Start { .. }));
    }

    #[test]
    fn grade_chunks_30s_and_triggers_at_60s() {
        let grade = Mutex::new(GradeState::default());
        assert!(!on_grade_sample(&grade, None, "u1", 29_999));
        assert_eq!(grade.lock().unwrap().pending_diff_sec, 0);
        assert!(!on_grade_sample(&grade, None, "u1", 1));
        assert_eq!(grade.lock().unwrap().pending_diff_sec, 30);
        assert!(on_grade_sample(&grade, None, "u1", 30_000));
        assert_eq!(grade.lock().unwrap().pending_diff_sec, 60);
    }
}
