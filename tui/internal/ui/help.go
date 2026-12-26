package ui

import (
	"strings"

	"github.com/charmbracelet/x/ansi"
)

// The help screen (?): every key. Keep docs/tui.md in step.

type helpSection struct {
	title string
	keys  [][2]string // key, what it does
}

// helpColumns are the sections, as shown side by side. Each column fits in 18
// lines, what a terminal of 24 has room for, and each line in 37 cells.
var helpColumns = [2][]helpSection{{
	{"Task list", [][2]string{
		{"↑ ↓  j k", "select a task"},
		{"PgUp PgDn", "jump by ten"},
		{"g G", "first or last"},
		{"enter", "fold or unfold a group"},
		{"← →", "fold, unfold"},
		{"- +", "fold or unfold all"},
		{"/", "search; esc clears it"},
		{"f", "show active, failed, done"},
		{"t", "group by step or by sample"},
		{"1-6", "details tab"},
		{"b", "back, after a link"},
	}},
}, {
	{"Selected task", [][2]string{
		{"v", "its files"},
		{"s", "its step and tool, in CWL"},
		{"R", "rerun from its step"},
	}},
	{"Run", [][2]string{
		{"c", "cancel it"},
		{"r", "rerun it once it has ended"},
		{"o", "open another run"},
		{"q", "quit; the run keeps going"},
	}},
	{"In a file", [][2]string{
		{"↑ ↓  g G", "scroll; also PgUp PgDn"},
		{"← →", "scroll sideways"},
		{"t", "table or text"},
		{"s", "step or tool, in CWL"},
		{"esc", "back"},
	}},
}}

const helpKeyW = 11

func helpColumn(sections []helpSection) []string {
	var out []string
	for i, s := range sections {
		if i > 0 {
			out = append(out, "")
		}
		out = append(out, bold.Render(s.title))
		for _, k := range s.keys {
			out = append(out, buttonSty.Render(padR(k[0], helpKeyW))+k[1])
		}
	}
	return out
}

// helpLines lays the columns out side by side, or one above the other if the
// terminal is too narrow.
func helpLines(inner int) []string {
	left, right := helpColumn(helpColumns[0]), helpColumn(helpColumns[1])
	const gap = 2
	w := (min(inner, 100) - gap) / 2
	for _, l := range append(append([]string{}, left...), right...) {
		if ansi.StringWidth(l) > w {
			return append(append(left, ""), right...)
		}
	}
	var out []string
	for i := range max(len(left), len(right)) {
		var a, b string
		if i < len(left) {
			a = left[i]
		}
		if i < len(right) {
			b = right[i]
		}
		out = append(out, padR(a, w+gap)+b)
	}
	return out
}

func (m Model) helpView(inner int) string {
	return head.Render("Keys") + "\n" + strings.Join(helpLines(inner)[m.helpFrom():], "\n")
}

// helpFrom is the first line shown, when they don't all fit.
func (m Model) helpFrom() int {
	return max(0, min(m.helpTop, len(helpLines(m.layout().inner))-m.viewRows()))
}

// helpKey scrolls if there is more to see. Any other key closes the help.
func (m Model) helpKey(key string) Model {
	if len(helpLines(m.layout().inner)) > m.viewRows() {
		switch key {
		case "down", "j", "pgdown":
			return m.helpScroll(1)
		case "up", "k", "pgup":
			return m.helpScroll(-1)
		}
	}
	m.help = false
	return m
}

func (m Model) helpScroll(by int) Model {
	m.helpTop = m.helpFrom() + by
	m.helpTop = m.helpFrom()
	return m
}

func (m Model) helpFooter() string {
	if len(helpLines(m.layout().inner)) > m.viewRows() {
		return "↑/↓ more · any other key: back"
	}
	return "any key or click: back"
}
