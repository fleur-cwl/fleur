package ui

import (
	"compress/gzip"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	tea "charm.land/bubbletea/v2"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
	"github.com/fleur-cwl/fleur/tui/internal/state"
)

func write(t *testing.T, dir, name, text string) string {
	t.Helper()
	p := filepath.Join(dir, name)
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestParseTables(t *testing.T) {
	dir := t.TempDir()
	for _, c := range []struct {
		name, text string
		header     []string
		rows       [][]string
	}{
		{"a.csv", "sample,reads\ns1,\"1,000\"\n\"s \"\"2\"\"\",20\n", []string{"sample", "reads"},
			[][]string{{"s1", "1,000"}, {`s "2"`, "20"}}},
		{"semi.csv", "a;b\nx;1,5\n", []string{"a", "b"}, [][]string{{"x", "1,5"}}},
		{"crlf.csv", "\ufeffa,b\r\nx,1\r\n", []string{"a", "b"}, [][]string{{"x", "1"}}},
		{"multi.csv", "a,b\nx,\"two\nlines\"\n", []string{"a", "b"}, [][]string{{"x", "two lines"}}},
		// a stray quote in a .tsv is just a character; short rows are fine
		{"q.tsv", "a\tb\n5\" gap\t1\ny\n", []string{"a", "b"}, [][]string{{`5" gap`, "1"}, {"y"}}},
		{"nohead.tsv", "chr1\t10\nchr2\t20\n", nil, [][]string{{"chr1", "10"}, {"chr2", "20"}}},
		// featureCounts: a comment above the header
		{"counts.tsv", "# Program:x\nGeneid\tn\ng1\t3\n", []string{"Geneid", "n"}, [][]string{{"g1", "3"}}},
		{"x.vcf", "##fileformat\n##source\n#CHROM\tPOS\nchr1\t5\n", []string{"#CHROM", "POS"}, [][]string{{"chr1", "5"}}},
	} {
		d := readDocument(write(t, dir, c.name, c.text))
		if d.table == nil {
			t.Errorf("%s: no table (%s)", c.name, d.note)
			continue
		}
		if !reflect.DeepEqual(d.table.header, c.header) || !reflect.DeepEqual(d.table.rows, c.rows) {
			t.Errorf("%s: header %q rows %q", c.name, d.table.header, d.table.rows)
		}
	}
	if d := readDocument(write(t, dir, "log.txt", "just\nwords\n")); d.table != nil || len(d.lines) != 2 {
		t.Errorf("text: %+v", d)
	}
	n := parseTable([]string{"id\tn\tpct\tmixed", "a\t1\t5%\t1", "b\t\t.\tx"}, '\t')
	if !reflect.DeepEqual(n.numeric, []bool{false, true, true, false}) {
		t.Errorf("numeric columns: %v", n.numeric)
	}
}

func TestReadDocument(t *testing.T) {
	dir := t.TempDir()
	gz := filepath.Join(dir, "a.tsv.gz")
	f, _ := os.Create(gz)
	z := gzip.NewWriter(f)
	fmt.Fprint(z, "a\tb\nx\t1\n")
	z.Close()
	f.Close()
	if d := readDocument(gz); d.table == nil || !isTable(gz) {
		t.Errorf("a gzipped table: %+v", d)
	}
	for name, want := range map[string]string{"bin": "binary", "empty": "empty"} {
		text := map[string]string{"bin": "BAM\x01\x00\x00", "empty": ""}[name]
		if d := readDocument(write(t, dir, name, text)); !strings.Contains(d.note, want) {
			t.Errorf("%s: note %q", name, d.note)
		}
	}
	if d := readDocument(filepath.Join(dir, "gone")); d.note == "" {
		t.Error("a missing file has no note")
	}
	if d := readDocument(write(t, dir, "esc", "a\x1b[2Jb\x07\x1b]0;x\x07c")); d.lines[0] != "abc" {
		t.Errorf("escape sequences: %q", d.lines[0])
	}
	big := readDocument(write(t, dir, "big.csv", "a,b\n"+strings.Repeat("xxxxxxxx,1234567\n", 300_000)))
	if last := big.table.rows[len(big.table.rows)-1]; !big.cut || len(last) != 2 || last[1] != "1234567" {
		t.Errorf("a big file: cut %v, last row %q", big.cut, last)
	}
}

// viewerModel is a run whose one task made wide.csv and read in.txt.
func viewerModel(t *testing.T) Model {
	wd := t.TempDir()
	var b strings.Builder
	b.WriteString("sample")
	for c := 1; c <= 30; c++ {
		fmt.Fprintf(&b, ",col%02d", c)
	}
	for r := 1; r <= 200; r++ {
		fmt.Fprintf(&b, "\nsample%03d", r)
		for c := 1; c <= 30; c++ {
			fmt.Fprintf(&b, ",%d", 1000*r+c)
		}
	}
	csv := write(t, wd, "out/wide.csv", b.String()+"\n")
	in := write(t, t.TempDir(), "in.txt", "hello\nthere\n")
	write(t, wd, ".command.sh", "tool\n")
	st := state.Fold([]fleur.Event{
		{Seq: 1, T: 1, Event: "run-start", Data: map[string]any{"name": "x"}},
		{Seq: 2, T: 2, Event: "task-start", Data: map[string]any{"workdir": wd, "step": "stats",
			"inputs": []any{map[string]any{"param": "i", "class": "File", "path": in, "size": 12.0}}}},
		{Seq: 3, T: 3, Event: "task-done", Data: map[string]any{"workdir": wd, "exit": 0.0, "success?": true}},
		{Seq: 4, T: 4, Event: "task-outputs", Data: map[string]any{"workdir": wd,
			"outputs": []any{map[string]any{"param": "o", "class": "File", "path": csv, "size": 9.0}}}},
	})
	m := New(fleur.Run{Name: "x"}, nil, st)
	next, _ := m.Update(tea.WindowSizeMsg{Width: 100, Height: 30})
	return next.(Model)
}

// do sends a message and runs the file reads that follow.
func do(m Model, msg tea.Msg) Model {
	next, cmd := m.Update(msg)
	m = next.(Model)
	if cmd != nil {
		switch out := cmd().(type) {
		case filesMsg, docMsg, fileMsg:
			next, _ = m.Update(out)
			m = next.(Model)
		}
	}
	return m
}

func has(t *testing.T, m Model, wants ...string) {
	t.Helper()
	out := plain(m)
	for _, w := range wants {
		if !strings.Contains(out, w) {
			t.Errorf("lacks %q:\n%s", w, out)
		}
	}
	for i, l := range strings.Split(out, "\n") {
		if n := cellWidth(l); n > 100 {
			t.Errorf("line %d is %d wide", i, n)
		}
	}
}

func TestViewer(t *testing.T) {
	key := func(s string) tea.Msg { return tea.KeyPressMsg{Code: []rune(s)[0], Text: s} }
	enter, esc := tea.KeyPressMsg{Code: tea.KeyEnter}, tea.KeyPressMsg{Code: tea.KeyEscape}
	right := tea.KeyPressMsg{Code: tea.KeyRight}
	m := do(viewerModel(t), key("v"))
	has(t, m, "Files", "stats", "3 files", "wide.csv", "output", "in.txt", "input", ".command.sh")
	m = do(m, enter)
	has(t, m, "wide.csv", "rows 1–", "of 200", "columns 1–11 of 31", "sample  ", "col01", "sample001", "1001", "t as text")
	height := strings.Count(plain(m), "\n")
	m = do(m, key("G"))
	has(t, m, "col01", "sample200", "–200 of 200") // the header stays
	m = do(m, right)
	has(t, m, "sample200", "col02")
	if strings.Contains(plain(m), "col01") {
		t.Error("→ did not scroll past the first column")
	}
	for range 60 {
		m = do(m, right)
	}
	has(t, m, "sample200", "col30", "200030", "–31 of 31") // the first column stays
	m = do(m, key("t"))
	has(t, m, "sample,col01", "lines 1–", "t as a table")
	if h := strings.Count(plain(m), "\n"); h != height {
		t.Errorf("the height changed from %d to %d", height, h)
	}
	m = do(m, esc)
	m = do(do(m, key("j")), enter)
	has(t, m, "in.txt", "hello", "2 lines")
	if m = do(do(m, esc), esc); m.view != nil {
		t.Error("esc did not close the viewer")
	}
	has(t, m, "Steps", "Tasks", "v files")
}

func TestClickOpensAFile(t *testing.T) {
	esc := tea.KeyPressMsg{Code: tea.KeyEscape}
	click := func(m Model, text string) Model {
		for y, l := range strings.Split(plain(m), "\n") {
			if y > m.layout().detailTop && strings.Contains(l, text) {
				return do(m, tea.MouseClickMsg{X: 6, Y: y, Button: tea.MouseLeft})
			}
		}
		t.Fatalf("no line with %q:\n%s", text, plain(m))
		return m
	}
	m := viewerModel(t)
	m.scroll = 3
	m = click(m, "wide.csv") // in the overview
	has(t, m, "wide.csv", "sample001")
	if m = do(m, esc); m.view != nil {
		t.Error("esc did not go back to where the file was clicked")
	}
	m = do(m, tea.KeyPressMsg{Code: '6', Text: "6"})
	m = settle(m)
	m = click(m, ".command.sh") // in the files tab
	has(t, m, ".command.sh", "1 line")
}

// sourceModel is a run of a workflow whose step align (per sample) runs
// tools/bwa.cwl. The files are older than the run.
func sourceModel(t *testing.T, steps ...any) Model {
	d := t.TempDir()
	run := filepath.Join(d, "work/.fleur/runs/r1")
	wf := write(t, d, "wf.cwl", "class: Workflow\nsteps:\n"+strings.Repeat("  # filler\n", 40)+
		"  align:\n    run: tools/bwa.cwl\n    out: [bam]\n  other: {run: gone.cwl}\n"+strings.Repeat("# end\n", 40))
	write(t, d, "tools/bwa.cwl", "class: CommandLineTool\ndoc: |\n  Aligns reads: all of them\nbaseCommand: bwa\n")
	write(t, run, "run.edn", fmt.Sprintf("{:document %q}", wf))
	st := state.Fold([]fleur.Event{
		{Seq: 1, T: 1 << 50, Event: "run-start", Data: map[string]any{"name": "x", "cwd": d}},
		{Seq: 2, T: 1<<50 + 1, Event: "task-start", Data: map[string]any{"workdir": d + "/work/ab/c", "step": "t", "path": steps}},
	})
	m := New(fleur.Run{Name: "x", ID: "r1", Dir: run}, nil, st)
	next, _ := m.Update(tea.WindowSizeMsg{Width: 100, Height: 30})
	return next.(Model)
}

func TestSourceView(t *testing.T) {
	key := func(s string) tea.Msg { return tea.KeyPressMsg{Code: []rune(s)[0], Text: s} }
	esc := tea.KeyPressMsg{Code: tea.KeyEscape}
	// s finds the source, then reads the file
	open := func(m Model) Model {
		next, cmd := m.Update(key("s"))
		next, cmd = next.(Model).Update(cmd())
		if cmd != nil {
			next, _ = next.(Model).Update(cmd())
		}
		return next.(Model)
	}
	m := open(sourceModel(t, "align", 2.0))
	has(t, m, "step align", "tool bwa.cwl", "43    align:", "44      run: tools/bwa.cwl", "wf.cwl", "of 86")
	if strings.Contains(plain(m), "newer than the run") {
		t.Error("the file is older than the run")
	}
	m = do(m, key("s"))
	has(t, m, "1  class: CommandLineTool", "baseCommand: bwa", "tools/bwa.cwl", "4 lines")
	// the title's tabs can be clicked
	m = do(m, tea.MouseClickMsg{X: 5, Y: headerH, Button: tea.MouseLeft})
	has(t, m, "43    align:")
	if m = do(m, esc); m.view != nil {
		t.Error("esc did not close the source")
	}
	m.st.Run.Start = 1
	has(t, open(m), "newer than the run")

	has(t, open(sourceModel(t, "other")), "step other", "no tool: ", "gone.cwl")
	has(t, open(sourceModel(t, "nope")), "Can't show its CWL", `no step "nope" in wf.cwl`)
	if m = do(open(sourceModel(t, "nope")), key("s")); m.view != nil {
		t.Error("s did not close the view")
	}
}

func TestYamlLine(t *testing.T) {
	coloured := func(l string) bool { return yamlLine(l) != l && ansiRe.ReplaceAllString(yamlLine(l), "") == l }
	for _, l := range []string{"class: Workflow", "  - id: x", "    fleur:tag: $(inputs.x)", `  "run": "a.cwl"`, "# note"} {
		if !coloured(l) {
			t.Errorf("not coloured: %q", l)
		}
	}
	for _, l := range []string{"  Aligns reads: all of them", "", "  plain", "https://x.org"} {
		if yamlLine(l) != l {
			t.Errorf("coloured: %q", l)
		}
	}
}
