package source

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func put(t *testing.T, path, text string) string {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
	return path
}

// text is the place's lines.
func text(t *testing.T, p *Place) string {
	t.Helper()
	b, err := os.ReadFile(p.File)
	if err != nil {
		t.Fatal(err)
	}
	if p.From == 0 {
		return string(b)
	}
	return strings.Join(strings.Split(string(b), "\n")[p.From-1:p.To], "\n")
}

func find(t *testing.T, doc, steps, workdir string) Source {
	t.Helper()
	var path []string
	if steps != "" {
		path = strings.Split(steps, "/")
	}
	s, err := Find(doc, path, workdir)
	if err != nil {
		t.Fatalf("%s: %v", steps, err)
	}
	return s
}

func TestFind(t *testing.T) {
	d := t.TempDir()
	tool := put(t, d+"/tools/a b.cwl", "class: CommandLineTool\n")
	put(t, d+"/sub.cwl", "class: Workflow\nsteps:\n  - id: two\n    run: tools/a%20b.cwl\n\n  - id: three\n    run: x.cwl\n")
	one := "  one:\n    # what it does\n    run: tools/a b.cwl\n\n    in: {}"
	inline := "    run:\n      class: ExpressionTool\n      expression: |\n        ${ return 1; }"
	wf := put(t, d+"/wf.cwl", "class: Workflow\nsteps:\n"+one+"\n\n  # about sub\n  sub: {run: sub.cwl}\n  inline:\n"+inline+
		"\n    in: {}\n  gone: {run: gone.cwl}\noutputs: {}\n")

	s := find(t, wf, "one", d)
	if got := text(t, s.Step); got != one {
		t.Errorf("step one:\n%s", got)
	}
	if s.Tool.File != tool || s.Tool.From != 0 || s.Tool.Name != "a b.cwl" {
		t.Errorf("its tool: %+v", s.Tool)
	}
	s = find(t, wf, "sub/two", d)
	if got := text(t, s.Step); got != "  - id: two\n    run: tools/a%20b.cwl" || s.Tool.File != tool {
		t.Errorf("a step of a sub-workflow:\n%s\n%+v", got, s.Tool)
	}
	if s = find(t, wf, "inline", d); text(t, s.Tool) != inline || s.Tool.Name != "inline tool" {
		t.Errorf("an inline tool:\n%s", text(t, s.Tool))
	}
	if s = find(t, tool, "", d); s.Step != nil || s.Tool.File != tool {
		t.Errorf("a tool on its own: %+v", s)
	}
	if s, err := Find(wf, []string{"gone"}, d); err == nil || s.Step == nil || s.Tool != nil {
		t.Errorf("a missing tool: %+v %v", s, err)
	}
	for _, c := range [][2]string{{wf, "nope"}, {wf, "one/deeper"}, {d + "/none.cwl", "one"}, {"", "one"}} {
		if s, err := Find(c[0], strings.Split(c[1], "/"), d); err == nil {
			t.Errorf("%v: found %+v", c, s)
		}
	}
}

func TestGraphJSONAndURLs(t *testing.T) {
	d := t.TempDir()
	g := put(t, d+"/g.cwl", "$graph:\n- id: main\n  class: Workflow\n  steps:\n    one: {run: '#tool'}\n- id: tool\n  class: CommandLineTool\n")
	s := find(t, g, "one", d)
	if got := text(t, s.Tool); got != "- id: tool\n  class: CommandLineTool" || s.Tool.Name != "g.cwl#tool" {
		t.Errorf("$graph: %q %+v", got, s.Tool)
	}
	j := put(t, d+"/j.cwl", `{
  "class": "Workflow",
  "steps": {
    "one": {
      "run": "g.cwl#tool"
    },
    "two": {}
  }
}`)
	if s = find(t, j, "one", d); text(t, s.Step) != "    \"one\": {\n      \"run\": \"g.cwl#tool\"\n    }," {
		t.Errorf("JSON:\n%s", text(t, s.Step))
	}
	const u = "https://example.org/tools/wf.cwl"
	r := put(t, d+"/r.cwl", "class: Workflow\nsteps:\n  far: {run: '"+u+"'}\n")
	if s, err := Find(r, []string{"far", "in"}, d); err == nil {
		t.Errorf("not downloaded: %+v", s)
	}
	put(t, cacheFile(d, u), "class: Workflow\nsteps:\n  in: {run: t.cwl}\n")
	put(t, cacheFile(d, "https://example.org/tools/t.cwl"), "class: CommandLineTool\n")
	s = find(t, r, "far/in", d)
	if s.Step.URL != u || s.Tool.URL != "https://example.org/tools/t.cwl" {
		t.Errorf("by URL: %+v %+v", s.Step, s.Tool)
	}
}

func TestDocument(t *testing.T) {
	d := t.TempDir()
	put(t, d+"/run.edn", "{:name \"x\",\n :document\n \"/a/my \\\"wf\\\".cwl\",\n :status :succeeded}")
	if got := Document(d); got != `/a/my "wf".cwl` {
		t.Errorf("document %q", got)
	}
	put(t, d+"/run.edn", "{:document nil}")
	if got := Document(d); got != "" {
		t.Errorf("document %q", got)
	}
}
