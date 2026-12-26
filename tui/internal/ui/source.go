package ui

import (
	"fmt"
	"path/filepath"
	"regexp"
	"strings"

	tea "charm.land/bubbletea/v2"
	"github.com/charmbracelet/x/ansi"

	"github.com/fleur-cwl/fleur/tui/internal/source"
	"github.com/fleur-cwl/fleur/tui/internal/state"
)

// cwlSource is what the viewer shows for s: the selected task's step in its
// workflow, and the tool the step runs.
type cwlSource struct {
	places []srcPlace
	cur    int
	found  bool   // the search is over
	note   string // why something is missing
}

type srcPlace struct {
	kind string // "step" or "tool"
	*source.Place
}

type sourceMsg struct {
	workdir string // of the task
	src     source.Source
	err     error
}

// viewSource opens the viewer on the CWL that defines task t.
func (m Model) viewSource(t *state.Task) (Model, tea.Cmd) {
	m.view, m.status = &viewer{task: t.Name(), workdir: t.Workdir, direct: true, src: &cwlSource{}}, ""
	runDir, cwd, wd, steps, task := m.run.Dir, m.st.Run.Cwd, m.workdir(), t.Steps, t.Workdir
	return m, func() tea.Msg {
		doc := source.Document(runDir)
		if doc != "" && !filepath.IsAbs(doc) {
			doc = filepath.Join(cwd, doc)
		}
		src, err := source.Find(doc, steps, wd)
		return sourceMsg{task, src, err}
	}
}

func (v *viewer) setSource(msg sourceMsg) tea.Cmd {
	s := &cwlSource{found: true}
	v.src = s
	if msg.err != nil {
		s.note = printable(strings.ReplaceAll(msg.err.Error(), "\n", " "))
	}
	if msg.src.Step != nil {
		s.places = append(s.places, srcPlace{"step", msg.src.Step})
	}
	if msg.src.Tool != nil {
		s.places = append(s.places, srcPlace{"tool", msg.src.Tool})
	}
	if len(s.places) == 0 {
		return nil
	}
	return v.showPlace(0)
}

// showPlace switches to the step (0) or the tool (1).
func (v *viewer) showPlace(i int) tea.Cmd {
	if i < 0 || i >= len(v.src.places) {
		return nil
	}
	s := *v.src
	s.cur = i
	v.src = &s
	cmd := v.open(s.places[i].File)
	v.text = true
	return cmd
}

// showLines scrolls to the lines the source is about, once it is read.
func (v *viewer) showLines(rows int) {
	if v.src == nil || v.doc == nil || v.doc.note != "" {
		return
	}
	if from := v.src.places[v.src.cur].From; from > 0 {
		v.top = max(0, min(from-3, len(v.doc.lines)-rows)) // with two lines before it
	}
}

// gutter is the width of the line numbers.
func (v *viewer) gutter() int {
	if v.src == nil || v.doc == nil {
		return 0
	}
	return len(fmt.Sprint(len(v.doc.lines))) + 2
}

type srcHit struct {
	x0, x1 int
	open   func(*viewer) tea.Cmd
}

// sourceBar is the pane's title: "step align" and "tool bwa.cwl", which can be
// clicked.
func (v *viewer) sourceBar() (string, []srcHit) {
	var b strings.Builder
	var hits []srcHit
	x := 0
	for i, p := range v.src.places {
		s := option(p.kind+" "+printable(p.Name), i == v.src.cur)
		w := ansi.StringWidth(s)
		hits = append(hits, srcHit{x, x + w, func(v *viewer) tea.Cmd { return v.showPlace(i) }})
		b.WriteString(s)
		x += w
	}
	if len(hits) == 0 {
		b.WriteString(head.Render("Source") + dim.Render("  of ") + bold.Render(v.task))
	}
	return b.String(), hits
}

var (
	yamlKeyRe     = regexp.MustCompile(`^(\s*(?:- +)*)("[^"]*"|[A-Za-z_$][\w$.:/-]*)(:)(\s|$)`)
	yamlCommentRe = regexp.MustCompile(`^\s*#`)
)

// yamlLine colours a line's key, or dims a comment.
func yamlLine(l string) string {
	if yamlCommentRe.MatchString(l) {
		return dim.Render(l)
	}
	if m := yamlKeyRe.FindStringSubmatchIndex(l); m != nil {
		return l[:m[4]] + buttonSty.Render(l[m[4]:m[5]]) + l[m[5]:]
	}
	return l
}

// sourceView is the viewer's pane for s: the file, with line numbers. Lines
// that aren't part of the step or tool are dimmed.
func (m Model) sourceView(inner, rows int) string {
	v, s := m.view, m.view.src
	title, _ := v.sourceBar()
	switch {
	case !s.found:
		return title + "\n" + dim.Render("…")
	case len(s.places) == 0:
		return title + "\n" + ansi.Hardwrap("Can't show its CWL: "+s.note, inner, true)
	case v.doc == nil:
		return title + "\n" + dim.Render("…")
	case v.doc.note != "":
		return title + "\n" + dim.Render(v.doc.note)
	}
	p, d := s.places[s.cur], v.doc
	end := min(len(d.lines), v.top+rows)
	where := p.File
	if p.URL != "" {
		where = p.URL
	} else if rel, err := filepath.Rel(m.st.Run.Cwd, p.File); err == nil && !strings.HasPrefix(rel, "..") {
		where = rel
	}
	where = printable(where)
	switch {
	case s.note != "":
		title += colored("failed", " no tool: "+s.note)
	case p.URL == "" && m.st.Run.Start > 0 && d.mtime > m.st.Run.Start:
		title += colored("running", " newer than the run")
	}
	title += dim.Render(" " + span("lines", v.top, end, len(d.lines)) + " · " + where)
	g := v.gutter()
	var body []string
	for i := min(v.top, end); i < end; i++ {
		n := i + 1
		l := d.lines[i]
		num := dim.Render(padL(fmt.Sprint(n), g-2)) + "  "
		if p.From > 0 && (n < p.From || n > p.To) {
			l = dim.Render(l)
		} else {
			l = yamlLine(l)
		}
		body = append(body, num+truncANSI(ansi.TruncateLeft(l, v.left, ""), inner-g))
	}
	return title + "\n" + strings.Join(body, "\n")
}
