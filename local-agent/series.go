package main

import (
	"context"
	"fmt"
	"math/rand/v2"
	"time"

	"databuddy/local-agent/internal/welink"
)

type seriesPlan struct {
	Rules []welink.SeriesRule `json:"rules"`
	Dates []string            `json:"dates"`
}

// The service chooses the business timezone and days to catch up. Bound
// each refresh independently even when the user belongs to many projects.
func (p seriesPlan) valid() bool {
	if len(p.Rules) == 0 || len(p.Rules) > 100 || len(p.Dates) == 0 || len(p.Dates) > 3 {
		return false
	}
	seen := make(map[string]bool)
	for _, date := range p.Dates {
		if _, err := time.Parse(time.DateOnly, date); err != nil || seen[date] {
			return false
		}
		seen[date] = true
	}
	return true
}

// One idle action per cycle: recheck the ordinary queue after each LIST
// and after each matching occurrence. Never cache complete date listings,
// credentials or transcripts, and discard stale plans after sleep/offline.
type seriesScan struct {
	next  time.Time
	plan  seriesPlan
	ready []welink.ReadyMeeting
}

func (s *seriesScan) clear() {
	s.plan = seriesPlan{}
	s.ready = nil
}

func (s *seriesScan) step(ctx context.Context, w *worker, c *welink.Connector) (bool, error) {
	now := time.Now()
	if !now.Before(s.next) {
		s.clear()
		s.next = now.Add(170*time.Second + rand.N(20*time.Second))
		var plan seriesPlan
		if err := w.api.post(ctx, "/series", struct{}{}, &plan); err != nil || !plan.valid() {
			// Older servers and temporary discovery failures should not
			// disable normal jobs. Only the regular claim controls the grant.
			return false, nil
		}
		s.plan = plan
		return true, nil
	}
	if len(s.ready) == 0 && len(s.plan.Dates) == 0 {
		return false, nil
	}
	if !w.configMatches() {
		return false, errChanged
	}
	if len(s.ready) == 0 {
		date := s.plan.Dates[0]
		s.plan.Dates = s.plan.Dates[1:]
		ready, err := c.ReadyMeetings(ctx, date, s.plan.Rules)
		if err != nil {
			fmt.Fprintln(w.log, "本机周期会议检查未完成，请核对 WeLink 登录状态和会议列表权限")
			s.clear()
			return false, nil
		}
		s.ready = ready
		return true, nil
	}
	var reply struct {
		Accepted bool `json:"accepted"`
	}
	err := w.api.post(ctx, "/series/ready", s.ready[0], &reply)
	s.ready[0] = welink.ReadyMeeting{}
	s.ready = s.ready[1:]
	if err == errRetry || err == errRevoked {
		s.clear()
		return false, nil
	}
	// The server may decline a stale or duplicate event. Never fetch
	// transcript content here. Only a separate, authorized IMPORT can do so.
	return true, nil
}
