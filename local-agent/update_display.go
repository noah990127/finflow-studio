package main

import (
	"context"
	"fmt"
	"regexp"
	"strings"
	"time"
)

// Only the paired desktop may ask for its own public update view. It contains
// neither a pairing secret nor package digests, installer paths or commands.
type updateSnapshot struct {
	Update   *updateDisplay
	Control  string
	Online   bool
	Unsynced bool `json:"-"`
}
type updateDisplay struct {
	Phase, Version, TargetVersion, UpdatedVersion string
	Progress                                      *int
	Downloaded                                    *int64 `json:"downloadedBytes"`
	Total                                         int64  `json:"totalBytes"`
	Rate                                          *int64 `json:"bytesPerSecond"`
	ReportedAt, UpdatedAt                         time.Time
}

func (a *API) readUpdate(ctx context.Context) (updateSnapshot, error) {
	ctx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	var reply updateSnapshot
	err := a.post(ctx, "/update/status", map[string]bool{"read": true}, &reply)
	return reply, err
}

// No tray (or a stalled Explorer) can prevent an update. Only the newest
// sample is relevant to the persistent indicator.
func (r updateReporter) publish(value updateSnapshot) {
	if r.events == nil {
		return
	}
	select {
	case <-r.events:
	default:
	}
	select {
	case r.events <- value:
	default:
	}
}

var versionLabel = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9.+_-]{0,63}$`)
var updateLabels = map[string]string{
	"STARTED": "自动更新已开启", "CHECKING": "正在检查更新", "CURRENT": "已是最新版本",
	"UPDATED": "更新成功", "UNPUBLISHED": "暂无已发布的安装包", "DOWNLOADING": "正在下载更新",
	"VERIFYING": "正在校验安装包", "PREPARING": "正在准备更新", "WAITING": "等待任务结束后安装",
	"INSTALLING": "正在安装并重启", "DEFERRED": "已推迟更新", "INCOMPATIBLE": "版本不兼容",
	"CHECK_FAILED": "检查更新失败", "DOWNLOAD_FAILED": "下载更新失败", "VERIFY_FAILED": "安装包校验失败",
	"INSTALL_FAILED": "安装失败", "RETAINED": "新版未生效，已恢复原版本", "SETUP_REQUIRED": "请检查企业安装包",
	"MANUAL": "本次运行不自动更新",
}

// Never echo unvalidated server text to the Windows shell or console. ETA is
// for the remaining bytes only. No download time is an installation promise.
func (s updateSnapshot) text(now time.Time) string {
	view := s.Update
	if view == nil || updateLabels[view.Phase] == "" {
		return "暂无更新信息"
	}
	title := updateLabels[view.Phase]
	stale := now.Sub(view.ReportedAt)
	if s.Control == "PENDING" && s.Online {
		return "已请求检查，等待本机响应"
	}
	if s.Control == "EXPIRED" && s.Online {
		return "未收到助手响应，请重试"
	}
	if !s.Online && !(view.Phase == "INSTALLING" && stale < 3*time.Minute) {
		title = "助手离线，上次状态 · " + title
	} else if view.Phase == "DOWNLOADING" && view.Progress != nil && *view.Progress >= 0 && *view.Progress <= 100 {
		title += fmt.Sprintf(" %d%%", min(*view.Progress, 99))
		if stale > 15*time.Second {
			title = "等待刷新 · " + title
		} else if view.Downloaded != nil && view.Total > 0 && view.Total <= 512<<20 && *view.Downloaded >= 0 && *view.Downloaded <= view.Total {
			if view.Rate != nil && *view.Rate > 0 && *view.Rate <= view.Total {
				seconds := max(1, (view.Total-*view.Downloaded+*view.Rate-1) / *view.Rate)
				if seconds < 60 {
					title += fmt.Sprintf(" · 下载约剩 %d 秒", seconds)
				} else {
					title += fmt.Sprintf(" · 下载约剩 %d 分钟", (seconds+59)/60)
				}
			} else {
				title += " · 估算下载时间中"
			}
		}
	} else if strings.HasSuffix(view.Phase, "_FAILED") {
		title += " · 在助手设置中选 6 重试"
	}
	if versionLabel.MatchString(view.Version) {
		title += " · " + view.Version
	}
	if versionLabel.MatchString(view.TargetVersion) {
		title += " → " + view.TargetVersion
	}
	if !view.ReportedAt.IsZero() {
		title += " · " + view.ReportedAt.Local().Format("01-02 15:04:05")
	}
	if s.Unsynced {
		title += " · 状态未同步"
	}
	return title
}
