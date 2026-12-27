// Package source finds where a task is defined: its step in a CWL workflow,
// and the tool that the step runs. It reads the files as they are on disk now,
// comments and all, and is the counterpart of fleur.source in the runner.
package source

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"

	"go.yaml.in/yaml/v3"
)

// Place is part of a file.
type Place struct {
	Name     string // the step's or tool's name
	File     string // the file to read
	URL      string // where File was downloaded from ("" = a local file)
	From, To int    // the lines it takes up, from 1; 0 = the whole file
}

// Source is where a task comes from.
type Source struct {
	Step *Place // nil for a tool run on its own
	Tool *Place // nil if it can't be found
}

var documentRe = regexp.MustCompile(`:document\s+"((?:[^"\\]|\\.)*)"`)

// Document is the CWL file that the run recorded in runDir started, "" if
// unknown.
func Document(runDir string) string {
	b, err := os.ReadFile(filepath.Join(runDir, "run.edn"))
	if err != nil {
		return ""
	}
	m := documentRe.FindSubmatch(b)
	if m == nil {
		return ""
	}
	return strings.NewReplacer(`\"`, `"`, `\\`, `\`).Replace(string(m[1]))
}

// at is a process (a workflow or tool) in a file.
type at struct {
	loc    string // a path or URL, maybe with a #fragment
	file   string // what to read it from
	lines  []string
	node   *yaml.Node
	from   int // its lines, if it is only part of the file
	to     int
	inline bool
}

// Find finds the task at `steps` (its path without scatter indices) of a run
// of `document`. A Source without a Tool comes with the reason.
func Find(document string, steps []string, workdir string) (Source, error) {
	if document == "" {
		return Source{}, errors.New("the run didn't record its CWL document")
	}
	cur, err := load(document, workdir)
	if err != nil {
		return Source{}, err
	}
	var src Source
	for _, id := range steps {
		key, step := entry(field(cur.node, "steps"), id)
		if step == nil {
			return Source{}, fmt.Errorf("no step %q in %s: has the file changed since?", id, filepath.Base(cur.file))
		}
		from, to := block(cur.lines, key.Line)
		src.Step = &Place{Name: id, File: cur.file, URL: remoteURL(cur.loc), From: from, To: to}
		runKey, run := entry(step, "run")
		switch {
		case run == nil:
			return src, fmt.Errorf("step %q has no run", id)
		case run.Kind == yaml.MappingNode:
			from, to := block(cur.lines, runKey.Line)
			cur = at{loc: cur.loc, file: cur.file, lines: cur.lines, node: run, from: from, to: to, inline: true}
		default:
			loc, err := resolve(run.Value, cur.loc)
			if err != nil {
				return src, err
			}
			if cur, err = load(loc, workdir); err != nil {
				return src, err
			}
		}
	}
	name := filepath.Base(cur.file)
	if cur.inline {
		name = "inline tool"
	} else if _, frag, ok := strings.Cut(cur.loc, "#"); ok {
		name += "#" + frag
	}
	src.Tool = &Place{Name: name, File: cur.file, URL: remoteURL(cur.loc), From: cur.from, To: cur.to}
	return src, nil
}

func isURL(s string) bool {
	l := strings.ToLower(s)
	return strings.HasPrefix(l, "http://") || strings.HasPrefix(l, "https://")
}

func remoteURL(loc string) string {
	if isURL(loc) {
		return loc
	}
	return ""
}

// load reads the process at `loc`.
func load(loc, workdir string) (at, error) {
	base, frag, _ := strings.Cut(loc, "#")
	file := base
	if isURL(base) {
		file = cacheFile(workdir, base)
	}
	b, err := os.ReadFile(file)
	if err != nil {
		if isURL(base) {
			return at{}, errors.New("no copy of " + base)
		}
		return at{}, err
	}
	var doc yaml.Node
	if err := yaml.Unmarshal(b, &doc); err != nil {
		return at{}, fmt.Errorf("%s: %w", filepath.Base(file), err)
	}
	if len(doc.Content) == 0 {
		return at{}, errors.New(filepath.Base(file) + " is empty")
	}
	p := at{loc: loc, file: file, lines: strings.Split(string(b), "\n"), node: deref(doc.Content[0])}
	if graph := field(p.node, "$graph"); graph != nil {
		if frag == "" {
			frag = "main"
		}
		key, n := entry(graph, shortID(frag))
		if n == nil {
			return at{}, fmt.Errorf("no %q in %s", frag, filepath.Base(file))
		}
		p.node = n
		p.from, p.to = block(p.lines, key.Line)
	}
	return p, nil
}

// cacheFile is where the runner keeps its copy of `u` (fleur.remote).
func cacheFile(workdir, u string) string {
	sum := sha256.Sum256([]byte(u))
	h := hex.EncodeToString(sum[:])
	name := "document.cwl"
	if p, err := url.Parse(u); err == nil {
		if b := path.Base(p.Path); b != "." && b != "/" {
			name = b
		}
	}
	return filepath.Join(workdir, ".fleur", "remote", h[:2], h[2:], name)
}

// resolve is the location that `ref` names in the document at `loc`.
func resolve(ref, loc string) (string, error) {
	base, _, _ := strings.Cut(loc, "#")
	unescape := func(s string) string { // my%20tool.cwl names "my tool.cwl"
		if p, err := url.PathUnescape(s); err == nil {
			return p
		}
		return s
	}
	switch {
	case isURL(ref):
		return ref, nil
	case strings.HasPrefix(ref, "#"):
		return base + ref, nil
	case strings.HasPrefix(ref, "file:"):
		u, err := url.Parse(ref)
		if err != nil {
			return "", err
		}
		if u.Fragment != "" {
			return u.Path + "#" + u.Fragment, nil
		}
		return u.Path, nil
	case isURL(base):
		b, err := url.Parse(base)
		if err != nil {
			return "", err
		}
		r, err := url.Parse(ref)
		if err != nil {
			return "", err
		}
		return b.ResolveReference(r).String(), nil
	case filepath.IsAbs(ref):
		return unescape(ref), nil
	}
	return filepath.Join(filepath.Dir(base), unescape(ref)), nil
}

func deref(n *yaml.Node) *yaml.Node {
	for n != nil && n.Kind == yaml.AliasNode {
		n = n.Alias
	}
	return n
}

func field(n *yaml.Node, name string) *yaml.Node {
	_, v := entry(n, name)
	return v
}

// entry is the entry `id` of a mapping, or of a list of things with an `id`:
// the node it starts at, and its value.
func entry(n *yaml.Node, id string) (key, value *yaml.Node) {
	if n = deref(n); n == nil {
		return nil, nil
	}
	switch n.Kind {
	case yaml.MappingNode:
		for i := 0; i+1 < len(n.Content); i += 2 {
			if k := n.Content[i]; k.Value == id || shortID(k.Value) == id {
				return k, deref(n.Content[i+1])
			}
		}
	case yaml.SequenceNode:
		for _, item := range n.Content {
			if item = deref(item); item.Kind == yaml.MappingNode {
				if v := field(item, "id"); v != nil && shortID(v.Value) == id {
					return item, item
				}
			}
		}
	}
	return nil, nil
}

// shortID: "#main/align" and "align" both name "align".
func shortID(id string) string {
	return id[strings.LastIndexAny(id, "#/")+1:]
}

// block is the range of lines, from 1, of the YAML block that starts at line
// `from`: the more indented lines after it, without trailing blanks and
// comments that belong to what follows.
func block(lines []string, from int) (int, int) {
	indent := func(l string) int { return len(l) - len(strings.TrimLeft(l, " ")) }
	top := indent(lines[from-1])
	to := from
	for i := from; i < len(lines); i++ {
		l := strings.TrimSpace(lines[i])
		if l == "" || strings.HasPrefix(l, "#") {
			continue // part of it only if more follows
		}
		// a closing bracket ends a flow-style value
		if in := indent(lines[i]); in < top || in == top && !strings.ContainsAny(l[:1], "]}") {
			break
		}
		to = i + 1
	}
	return from, to
}
