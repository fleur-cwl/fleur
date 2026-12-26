package ui

import (
	"time"

	tea "charm.land/bubbletea/v2"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
	"github.com/fleur-cwl/fleur/tui/internal/state"
)

// SnapshotOptions describe one rendered frame (for docs and screenshots).
type SnapshotOptions struct {
	Width, Height int
	Now           time.Time // the clock, for elapsed times
	Mode          string    // header label: "live", "replay", ...
	Select        string    // the task to select (label, tag or name; "" = the first row)
	Filter        string    // task filter: all, active, failed, done
	Open          bool      // unfold every task group
	BySample      bool      // group tasks by sample
	Query         string    // search
	Tab           string    // detail pane tab ("" = by the task's status)
	ConfirmCancel bool      // show the cancel prompt
	View          string    // open this file of the selected task (by name; "?" = the list; "keys" = the help screen instead; "step" or "tool" = its CWL)
	Light         bool      // the theme for a light background
}

// Snapshot renders one frame of the cockpit for `st` as it would appear on
// screen (ANSI text), reading the selected task's stderr from disk.
func Snapshot(run fleur.Run, st *state.State, o SnapshotOptions) string {
	applyTheme(!o.Light, true)
	m := New(run, nil, st)
	m.width, m.height, m.now, m.modeLabel = o.Width, o.Height, o.Now, o.Mode
	m.bySample, m.query = o.BySample, o.Query
	for i, f := range filters {
		if f.name == o.Filter {
			m.filter = i
		}
	}
	if o.Open {
		for _, g := range m.groups() {
			m.open[g.Key] = true
		}
	}
	for _, wd := range st.TaskOrder {
		if t := st.Tasks[wd]; o.Select != "" && (t.Label == o.Select || t.Tag == o.Select || t.Name() == o.Select) {
			for _, g := range m.groups() {
				for _, gt := range g.Tasks {
					if gt == t {
						m.open[g.Key] = true
					}
				}
			}
			m.selKey = "t:" + wd
		}
	}
	for i, tb := range tabs {
		if tb.name == o.Tab {
			m.tab = i
		}
	}
	if cmd := m.loadDetail(); cmd != nil {
		if msg, ok := cmd().(fileMsg); ok {
			m.text, m.missing, m.textFor = msg.text, msg.missing, msg.key
		}
	}
	if t := m.selected(); t != nil && o.View != "" && o.View != "keys" {
		var cmd tea.Cmd
		source := o.View == "step" || o.View == "tool"
		if source {
			m, cmd = m.viewSource(t)
		} else {
			m, cmd = m.viewFiles(t)
		}
		next, cmd := m.update(cmd())
		m = next.(Model)
		if source && cmd != nil {
			next, _ = m.update(cmd())
			if m = next.(Model); o.View == "tool" && len(m.view.src.places) > 1 {
				next, _ = m.update(m.view.showPlace(1)())
				m = next.(Model)
			}
		}
		for _, f := range m.view.files {
			if f.name == o.View {
				next, _ := m.update(m.view.open(f.path)())
				m = next.(Model)
				break
			}
		}
	}
	m.help = o.View == "keys"
	if o.ConfirmCancel {
		m.confirm, m.status = "cancel", "cancel this run? (y/n)"
	}
	return m.View().Content
}
