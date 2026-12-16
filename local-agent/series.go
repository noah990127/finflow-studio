package main

import (
	"context"
	"fmt"
	"math/rand/v2"
	"slices"
	"time"

	"databuddy/local-agent/internal/welink"
)

type seriesPlan struct {
	ScanID  string              `json:"scanId"`
	History []string            `json:"historyBindings"`
	Rules   []welink.SeriesRule `json:"rules"`
	Dates   []string            `json:"dates"`
}

// The service chooses the business timezone and days to catch up. Bound
// each refresh independently even when the user belongs to many projects.
func (p seriesPlan) valid() bool {
	if len(p.Rules) == 0 || len(p.Rules) > 100 || len(p.Dates) == 0 || len(p.Dates) > 4 {
		return false
	}
	if p.ScanID != "" && !uuid.MatchString(p.ScanID) {
		return false
	}
	if (len(p.History) > 0) != (len(p.Dates) == 4) || len(p.History) > len(p.Rules) {
		return false
	}
	for i, id := range p.History {
		if p.ScanID == "" || !uuid.MatchString(id) || slices.Contains(p.History[:i], id) ||
			!slices.ContainsFunc(p.Rules, func(r welink.SeriesRule) bool { return r.ID == id }) {
			return false
		}
	}
	if len(p.History) > 0 {
		first, _ := time.Parse(time.DateOnly, p.Dates[0])
		old, _ := time.Parse(time.DateOnly, p.Dates[3])
		if first.Sub(old) < 72*time.Hour || first.Sub(old) > 29*24*time.Hour {
			return false
		}
		for i := 1; i <= 2; i++ {
			if first.AddDate(0, 0, -i).Format(time.DateOnly) != p.Dates[i] {
				return false
			}
		}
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
	next    time.Time
	expires time.Time
	plan    seriesPlan
	ready   []welink.ReadyMeeting
}

func (s *seriesScan) clear() {
	s.expires = time.Time{}
	s.plan = seriesPlan{}
	s.ready = nil
}

// Acknowledge the complete, versioned pass, never a list of unbound meetings.
func (s *seriesScan) finish(ctx context.Context, w *worker, success bool) {
	if s.plan.ScanID != "" {
		var reply struct {
			Accepted bool `json:"accepted"`
		}
		if err := w.api.post(ctx, "/series/checked", map[string]any{"scanId": s.plan.ScanID, "success": success}, &reply); err != nil || !reply.Accepted {
			fmt.Fprintln(w.log, "周期会议检查回执未确认，下轮重新核对")
		}
	}
	s.clear()
}

func (s *seriesScan) step(ctx context.Context, w *worker, c *welink.Connector) (bool, error) {
	now := time.Now()
	if !now.Before(s.next) && !now.Before(s.expires) {
		s.clear()
		s.next = now.Add(170*time.Second + rand.N(20*time.Second))
		var plan seriesPlan
		if err := w.api.post(ctx, "/series", struct{}{}, &plan); err != nil || !plan.valid() {
			// Older servers and temporary discovery failures should not
			// disable normal jobs. Only the regular claim controls the grant.
			return false, nil
		}
		s.plan = plan
		if plan.ScanID != "" {
			s.expires = now.Add(15 * time.Minute)
		}
		return true, nil
	}
	if len(s.ready) == 0 && len(s.plan.Dates) == 0 {
		s.finish(ctx, w, true)
		return false, nil
	}
	if !w.configMatches() {
		return false, errChanged
	}
	if len(s.ready) == 0 {
		date := s.plan.Dates[0]
		s.plan.Dates = s.plan.Dates[1:]
		rules := s.plan.Rules
		if len(s.plan.Dates) == 0 && len(s.plan.History) > 0 {
			rules = nil
			for _, r := range s.plan.Rules {
				if slices.Contains(s.plan.History, r.ID) {
					rules = append(rules, r)
				}
			}
		}
		ready, err := c.ReadyMeetings(ctx, date, rules)
		if err != nil {
			fmt.Fprintln(w.log, "本机周期会议检查未完成，请核对 WeLink 登录状态和会议列表权限")
			s.finish(ctx, w, false)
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
	if err != nil || !reply.Accepted {
		s.finish(ctx, w, false)
		return false, nil
	}
	// The server may decline a stale or duplicate event. Never fetch
	// transcript content here. Only a separate, authorized IMPORT can do so.
	return true, nil
}
