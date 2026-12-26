package ui

import (
	"io/fs"
	"path/filepath"
	"strings"

	tea "charm.land/bubbletea/v2"
	"github.com/charmbracelet/x/ansi"

	"github.com/fleur-cwl/fleur/tui/internal/state"
)

// The viewer fills the screen below the header with a task's files (v), then
// with the one opened: a table for .csv and .tsv, else its text. Files are
// read from disk: the control socket is a Unix socket, so they are on this
// machine.
type viewer struct {
	task    string // the task's name
	workdir string
	files   []viewFile
	listed  bool // the files have been listed
	pick    int
	path    string // the file shown; "" = the list
	direct  bool   // opened by a click, without the list
	doc     *document
	text    bool // show the text even if there is a table
	top     int  // rows scrolled
	left    int  // columns scrolled (cells of text, without a table)
	src     *cwlSource
}

type viewFile struct {
	kind string // "output", "input" or "" (another file of the work dir)
	name string
	path string
	size int64
}

type (
	filesMsg struct {
		workdir string
		files   []viewFile
	}
	docMsg struct {
		path string
		doc  *document
	}
)

const leftStep = 16 // cells of text per ←/→

// viewFiles opens the viewer on the files of task t.
func (m Model) viewFiles(t *state.Task) (Model, tea.Cmd) {
	m.view, m.status = &viewer{task: t.Name(), workdir: t.Workdir}, ""
	return m, listFiles(t.Workdir, t.Outputs, t.Inputs)
}

// openFile opens the viewer on one file.
func (m *Model) openFile(t *state.Task, path string) tea.Cmd {
	m.view, m.status = &viewer{task: t.Name(), workdir: t.Workdir, direct: true}, ""
	return m.view.open(path)
}

func (v *viewer) open(path string) tea.Cmd {
	v.path, v.doc, v.text, v.top, v.left = path, nil, !isTable(path), 0, 0
	return func() tea.Msg { return docMsg{path, readDocument(path)} }
}

// listFiles lists a task's outputs, inputs and the other files of its work
// dir (its own, and three levels of out/).
func listFiles(wd string, outputs, inputs []state.File) tea.Cmd {
	return func() tea.Msg {
		var out, rest []viewFile
		seen := map[string]bool{}
		add := func(kind string, fs []state.File) {
			for _, f := range fs {
				if f.Class != "Directory" && f.Path != "" && !seen[f.Path] {
					seen[f.Path] = true
					out = append(out, viewFile{kind, filepath.Base(f.Path), f.Path, f.Size})
				}
			}
		}
		add("output", outputs)
		add("input", inputs)
		filepath.WalkDir(wd, func(p string, d fs.DirEntry, err error) error {
			if err != nil || p == wd {
				return nil
			}
			rel, _ := filepath.Rel(wd, p)
			if d.IsDir() {
				if strings.Count(rel, string(filepath.Separator)) >= 3 {
					return filepath.SkipDir
				}
				return nil
			}
			if seen[p] {
				return nil
			}
			if len(rest) >= 500 {
				return filepath.SkipAll
			}
			if info, err := d.Info(); err == nil {
				rest = append(rest, viewFile{"", rel, p, info.Size()})
			}
			return nil
		})
		return filesMsg{wd, append(out, rest...)}
	}
}

func (m Model) viewRows() int { return 1 + m.pickerRows() }

// scrollBy moves the file shown, keeping it on screen.
func (v *viewer) scrollBy(down, right, rows, width int) {
	if v.doc == nil || v.doc.note != "" {
		return
	}
	if t := v.table(); t != nil {
		if t.header != nil {
			rows--
		}
		v.top = max(0, min(v.top+down, len(t.rows)-rows))
		v.left = max(0, min(v.left+right, t.maxLeft(width)))
		return
	}
	width -= v.gutter()
	wide := 0
	for _, l := range v.doc.lines[min(v.top, len(v.doc.lines)):min(len(v.doc.lines), v.top+rows)] {
		wide = max(wide, cellWidth(l))
	}
	v.top = max(0, min(v.top+down, len(v.doc.lines)-rows))
	if right <= 0 || v.left+width < wide {
		v.left = max(0, v.left+right*leftStep)
	}
}

// table is what to show as a table, or nil to show the text.
func (v *viewer) table() *table {
	if v.text || v.doc == nil {
		return nil
	}
	return v.doc.table
}

// viewerKey handles a key while the viewer is shown.
func (m Model) viewerKey(key string) (Model, tea.Cmd) {
	v := *m.view
	m.view = &v
	rows, width := m.viewRows(), m.layout().inner
	if key == "q" {
		return m, tea.Quit
	}
	if v.src != nil && (key == "s" || key == "tab") {
		if len(v.src.places) < 2 {
			m.view = nil // nothing to switch to
			return m, nil
		}
		return m, v.showPlace(1 - v.src.cur)
	}
	if v.path == "" {
		switch key {
		case "esc", "v":
			m.view = nil
		case "down", "j":
			v.pick++
		case "up", "k":
			v.pick--
		case "pgdown", "ctrl+d":
			v.pick += 10
		case "pgup", "ctrl+u":
			v.pick -= 10
		case "home", "g":
			v.pick = 0
		case "end", "G":
			v.pick = len(v.files)
		case "enter", "space", "right", "l":
			if v.pick < len(v.files) {
				return m, v.open(v.files[v.pick].path)
			}
		}
		v.pick = max(0, min(v.pick, len(v.files)-1))
		return m, nil
	}
	const far = 1 << 40
	switch key {
	case "esc", "backspace", "v":
		if v.path, v.doc = "", nil; v.direct {
			m.view = nil
		}
	case "down", "j":
		v.scrollBy(1, 0, rows, width)
	case "up", "k":
		v.scrollBy(-1, 0, rows, width)
	case "pgdown", "space", "ctrl+d":
		v.scrollBy(rows-2, 0, rows, width)
	case "pgup", "ctrl+u":
		v.scrollBy(2-rows, 0, rows, width)
	case "home", "g":
		v.scrollBy(-far, 0, rows, width)
	case "end", "G":
		v.scrollBy(far, 0, rows, width)
	case "right", "l":
		v.scrollBy(0, 1, rows, width)
	case "left", "h":
		v.scrollBy(0, -1, rows, width)
	case "t":
		if v.doc != nil && v.doc.table != nil {
			v.text, v.top, v.left = !v.text, 0, 0
		}
	}
	return m, nil
}

// viewerWheel scrolls the list or the file.
func (m Model) viewerWheel(down, right int) Model {
	v := *m.view
	m.view = &v
	if v.path == "" {
		v.pick = max(0, min(v.pick+down, len(v.files)-1))
	} else {
		v.scrollBy(3*down, right, m.viewRows(), m.layout().inner)
	}
	return m
}

// viewerClick opens the file clicked in the list, at line y.
func (m Model) viewerClick(x, y int) (Model, tea.Cmd) {
	v := *m.view
	m.view = &v
	if v.src != nil && y == headerH {
		_, hits := v.sourceBar()
		for _, h := range hits { // in the title, one cell further in
			if x-3 >= h.x0 && x-3 < h.x1 {
				return m, h.open(&v)
			}
		}
	}
	if v.path != "" || v.src != nil {
		return m, nil
	}
	start, end := v.window(m.viewRows())
	if i := start + y - headerH - 1; i >= start && i < end {
		v.pick = i
		return m, v.open(v.files[i].path)
	}
	return m, nil
}

func (v *viewer) window(rows int) (start, end int) {
	start = max(0, min(v.pick-rows/2, len(v.files)-rows))
	return start, min(len(v.files), start+rows)
}

// viewerView is the viewer's pane: a title, then the list or the file.
func (m Model) viewerView(inner int) string {
	v, rows := m.view, m.viewRows()
	if v.src != nil {
		return m.sourceView(inner, rows)
	}
	if v.path == "" {
		start, end := v.window(rows)
		out := []string{head.Render("Files") + dim.Render("  of ") + bold.Render(v.task) +
			dim.Render("  "+span("files", start, end, len(v.files)))}
		nameW := 0
		for _, f := range v.files {
			nameW = max(nameW, cellWidth(f.name))
		}
		nameW = min(nameW, max(20, inner-20))
		for i := start; i < end; i++ {
			f := v.files[i]
			l := padR(truncANSI(f.name, nameW), nameW) + "  " + padL(sizeStr(f.size), 7) + "  "
			if i == v.pick {
				l = selSty.Render(l + padR(f.kind, 6))
			} else {
				l += dim.Render(f.kind)
			}
			out = append(out, l)
		}
		switch {
		case !v.listed:
			out = append(out, dim.Render("…"))
		case len(v.files) == 0:
			out = append(out, dim.Render("(no files)"))
		}
		return strings.Join(out, "\n")
	}

	title := head.Render(filepath.Base(v.path))
	d := v.doc
	switch {
	case d == nil:
		return title + "\n" + dim.Render("…")
	case d.note != "":
		return title + "\n" + dim.Render(d.note)
	}
	var note, body []string
	if t := v.table(); t != nil {
		if t.header != nil {
			rows--
		}
		cols, whole := t.columnsFrom(v.left, inner)
		if t.header != nil {
			body = append(body, bold.Render(truncANSI(t.line(t.header, cols), inner)))
		}
		end := min(len(t.rows), v.top+rows)
		for _, r := range t.rows[min(v.top, end):end] {
			body = append(body, truncANSI(t.line(r, cols), inner))
		}
		note = append(note, span("rows", v.top, end, len(t.rows)))
		n := len(t.widths)
		from := v.left + 1 // besides the first, which is always there
		if v.left == 0 {
			from = 0
		}
		to := cols[len(cols)-1] + 1
		if !whole && to == n { // the last one is cut off
			to--
		}
		note = append(note, span("columns", from, to, n))
		if t.hidden > 0 {
			note = append(note, span("comment lines", 0, t.hidden, t.hidden)+" hidden")
		}
	} else {
		end := min(len(d.lines), v.top+rows)
		for _, l := range d.lines[min(v.top, end):end] {
			body = append(body, truncANSI(ansi.TruncateLeft(l, v.left, ""), inner))
		}
		note = append(note, span("lines", v.top, end, len(d.lines)))
	}
	if d.cut {
		note = append(note, "only the first "+sizeStr(viewMax)+" of the file")
	}
	return title + dim.Render("   "+strings.Join(note, " · ")) + "\n" + strings.Join(body, "\n")
}

// viewerHelp is the footer while the viewer is shown.
func (m Model) viewerHelp() string {
	v := m.view
	if v.src != nil {
		help := "↑/↓ PgUp/PgDn scroll · ←/→ sideways"
		if len(v.src.places) > 1 {
			help += " · s step or tool"
		}
		return help + " · esc back · ? keys · q quit"
	}
	if v.path == "" {
		return "↑/↓ select · enter or click open · esc back · ? keys · q quit"
	}
	help := "↑/↓ PgUp/PgDn scroll · ←/→ sideways"
	if v.doc != nil && v.doc.table != nil {
		if v.text {
			help += " · t as a table"
		} else {
			help += " · t as text"
		}
	}
	return help + " · esc back · ? keys · q quit"
}
