package ui

import (
	"strings"
	"testing"

	tea "charm.land/bubbletea/v2"
)

func TestHelp(t *testing.T) {
	key := func(s string) tea.Msg { return tea.KeyPressMsg{Code: []rune(s)[0], Text: s} }
	esc, down := tea.KeyPressMsg{Code: tea.KeyEscape}, tea.KeyPressMsg{Code: tea.KeyDown}
	last := "step or tool, in CWL"

	m := viewerModel(t)
	has(t, m, "? keys")
	m = do(m, key("?"))
	has(t, m, "Keys", "Task list", "group by step or by sample", "Selected task", "In a file", last, "any key or click: back")
	if m = do(m, key("v")); m.help || m.view != nil {
		t.Error("a key did not just close the help")
	}
	// over an open file, which stays open
	m = do(do(do(m, key("v")), key("?")), esc)
	if m.help || m.view == nil {
		t.Error("closing the help should go back to the files")
	}
	m = do(m, esc)
	m = do(do(m, key("?")), tea.MouseClickMsg{X: 5, Y: 9, Button: tea.MouseLeft})
	if m.help {
		t.Error("a click did not close the help")
	}
	// ? can be searched for
	if m = do(do(m, key("/")), key("?")); m.help || m.query != "?" {
		t.Errorf("in a search: help %v, query %q", m.help, m.query)
	}

	// it all fits in 80x24; a smaller terminal scrolls
	m = viewerModel(t)
	for _, size := range [][2]int{{80, 24}, {60, 20}} {
		next, _ := m.Update(tea.WindowSizeMsg{Width: size[0], Height: size[1]})
		h := do(next.(Model), key("?"))
		scrolls := size[0] == 60
		if strings.Contains(plain(h), last) == scrolls {
			t.Errorf("%v:\n%s", size, plain(h))
		}
		for range 40 {
			if scrolls {
				h = do(h, down)
			}
		}
		if out := plain(h); !h.help || !strings.Contains(out, last) {
			t.Errorf("%v, scrolled down:\n%s", size, out)
		}
		if n := strings.Count(plain(h), "\n") + 1; n > size[1] {
			t.Errorf("%v: %d lines", size, n)
		}
	}
}
