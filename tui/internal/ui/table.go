package ui

import (
	"bytes"
	"compress/gzip"
	"encoding/csv"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"unicode/utf8"

	"charm.land/lipgloss/v2"
	"github.com/charmbracelet/x/ansi"
)

const (
	viewMax = 4 << 20 // bytes read (after unpacking) of a file in the viewer
	cellMax = 40      // widest column of a table
)

// document is a file read for the viewer.
type document struct {
	lines []string // as text, safe to print
	table *table   // nil: it doesn't look like one
	cut   bool     // only the first viewMax bytes were read
	mtime int64    // when the file was last changed (epoch ms)
	note  string   // instead of content: why there is none
}

// table is a delimited file, laid out.
type table struct {
	header  []string // nil: the first row is data
	rows    [][]string
	widths  []int
	numeric []bool // right-aligned columns
	hidden  int    // comment lines above the header
}

// readDocument reads the start of the file at `path`, unpacking .gz.
func readDocument(path string) *document {
	info, err := os.Stat(path)
	if err != nil {
		return &document{note: "(cannot read it: " + err.Error() + ")"}
	}
	if !info.Mode().IsRegular() { // a pipe would block
		return &document{note: "(not a regular file)"}
	}
	f, err := os.Open(path)
	if err != nil {
		return &document{note: "(cannot read it: " + err.Error() + ")"}
	}
	defer f.Close()
	var r io.Reader = f
	if strings.HasSuffix(strings.ToLower(path), ".gz") {
		z, err := gzip.NewReader(f)
		if err != nil {
			return &document{note: "(cannot unpack it: " + err.Error() + ")"}
		}
		r = z
	}
	b, err := io.ReadAll(io.LimitReader(r, viewMax+1))
	if err != nil && len(b) == 0 {
		return &document{note: "(cannot read it: " + err.Error() + ")"}
	}
	if bytes.IndexByte(b[:min(len(b), 8192)], 0) >= 0 {
		return &document{note: "(a binary file, " + sizeStr(info.Size()) + ")"}
	}
	d := &document{mtime: info.ModTime().UnixMilli()}
	if len(b) > viewMax {
		b, d.cut = b[:viewMax], true
		if i := bytes.LastIndexByte(b, '\n'); i > 0 { // whole lines only
			b = b[:i+1]
		}
	}
	text := printable(string(b))
	if strings.TrimSpace(text) == "" {
		return &document{note: "(empty)"}
	}
	d.lines = strings.Split(strings.TrimRight(text, "\n"), "\n")
	d.table = parseTable(d.lines, delimiter(d.lines, strings.HasSuffix(tableExt(path), "csv")))
	for i, l := range d.lines {
		d.lines[i] = strings.ReplaceAll(l, "\t", "    ")
	}
	return d
}

// printable drops what could upset the terminal: escape sequences and
// control characters other than tabs and newlines.
func printable(s string) string {
	s = strings.TrimPrefix(s, "\ufeff")
	s = strings.ReplaceAll(s, "\r\n", "\n")
	if !utf8.ValidString(s) {
		s = strings.ToValidUTF8(s, "?")
	}
	if strings.ContainsRune(s, '\x1b') {
		s = ansi.Strip(s)
	}
	return strings.Map(func(r rune) rune {
		switch {
		case r == '\t' || r == '\n':
			return r
		case r == '\r':
			return '\n'
		case r < ' ' || r >= 0x7f && r < 0xa0:
			return -1
		}
		return r
	}, s)
}

// tableExt is a file's extension, without a final .gz.
func tableExt(path string) string {
	return filepath.Ext(strings.TrimSuffix(strings.ToLower(path), ".gz"))
}

// isTable: shown as a table unless the user asks for the text.
func isTable(path string) bool {
	switch tableExt(path) {
	case ".csv", ".tsv", ".tab":
		return true
	}
	return false
}

// delimiter guesses what separates the cells, from the first line that isn't
// a comment. A .csv may use semicolons or tabs.
func delimiter(lines []string, isCSV bool) rune {
	first := ""
	for _, l := range lines {
		if first = l; !strings.HasPrefix(l, "#") {
			break
		}
	}
	order := "\t,;"
	if isCSV {
		order = ",;\t"
	}
	for _, d := range order {
		if strings.ContainsRune(first, d) {
			return d
		}
	}
	return rune(order[0])
}

func splitRows(lines []string, delim rune) [][]string {
	if delim == '\t' { // no quoting: a stray " must not swallow lines
		out := make([][]string, len(lines))
		for i, l := range lines {
			out[i] = strings.Split(l, "\t")
		}
		return out
	}
	r := csv.NewReader(strings.NewReader(strings.Join(lines, "\n")))
	r.Comma, r.LazyQuotes, r.FieldsPerRecord = delim, true, -1
	rows, err := r.ReadAll()
	if err != nil {
		return nil
	}
	return rows
}

// parseTable lays out delimited lines; nil if they have only one column.
func parseTable(lines []string, delim rune) *table {
	// comments above the header ("# made by ...") have another number of
	// cells than the rows; "#CHROM  POS ..." has the same, and is the header
	lead := 0
	for lead < len(lines) && strings.HasPrefix(lines[lead], "#") {
		lead++
	}
	from := lead
	if lead > 0 && lead < len(lines) {
		cells := func(l string) int { return strings.Count(l, string(delim)) }
		if cells(lines[lead-1]) == cells(lines[lead]) && cells(lines[lead]) > 0 {
			from--
		}
	} else {
		from = 0
	}
	rows := splitRows(lines[from:], delim)
	n := 0
	for _, r := range rows {
		n = max(n, len(r))
	}
	if n < 2 {
		return nil
	}
	t := &table{rows: rows, hidden: from, widths: make([]int, n), numeric: make([]bool, n)}
	for _, r := range rows {
		for i, c := range r {
			r[i] = strings.TrimSpace(strings.NewReplacer("\n", " ", "\t", " ").Replace(c))
		}
	}
	header := len(rows) > 1
	for _, c := range rows[0] {
		if isNumber(c) {
			header = false
		}
	}
	if header {
		t.header, t.rows = rows[0], rows[1:]
	}
	numbers, words := make([]int, n), make([]int, n)
	for _, r := range t.rows {
		for i, c := range r {
			t.widths[i] = max(t.widths[i], cellWidth(c))
			switch {
			case isNumber(c):
				numbers[i]++
			case c != "" && c != "." && c != "-" && c != "NA":
				words[i]++
			}
		}
	}
	for i := range t.widths {
		if i < len(t.header) {
			t.widths[i] = max(t.widths[i], cellWidth(t.header[i]))
		}
		t.widths[i] = max(1, min(t.widths[i], cellMax))
		t.numeric[i] = numbers[i] > 0 && words[i] == 0
	}
	return t
}

func isNumber(s string) bool {
	if s == "" || !strings.ContainsAny(s[:1], "0123456789.+-") {
		return false // not "nan" or "inf", which are also words
	}
	_, err := strconv.ParseFloat(strings.TrimSuffix(s, "%"), 64)
	return err == nil
}

func cellWidth(s string) int {
	for i := 0; i < len(s); i++ {
		if s[i] >= 0x80 {
			return lipgloss.Width(s)
		}
	}
	return len(s)
}

// columnsFrom are the columns that fit in `width` when scrolled `left` columns
// to the right (the first column stays). A column that would be cut off is left
// out, as part of a number is misleading, unless it is all there is to show.
// `whole`: the last column shows, uncut.
func (t *table) columnsFrom(left, width int) (cols []int, whole bool) {
	used := t.widths[0]
	cols = []int{0}
	for i := 1 + left; i < len(t.widths); i++ {
		if used += 2 + t.widths[i]; used > width {
			if len(cols) == 1 {
				cols = append(cols, i)
			}
			return cols, false
		}
		cols = append(cols, i)
	}
	return cols, true
}

// maxLeft is how far right the table scrolls: until its last column shows.
func (t *table) maxLeft(width int) int {
	for l := 0; l < len(t.widths)-2; l++ {
		if _, whole := t.columnsFrom(l, width); whole {
			return l
		}
	}
	return max(0, len(t.widths)-2)
}

// line renders the cells `cols` of a row.
func (t *table) line(row []string, cols []int) string {
	out := make([]string, len(cols))
	for k, i := range cols {
		c := ""
		if i < len(row) {
			c = truncANSI(row[i], t.widths[i])
		}
		if t.numeric[i] {
			out[k] = padL(c, t.widths[i])
		} else {
			out[k] = padR(c, t.widths[i])
		}
	}
	return strings.Join(out, "  ")
}

// span says which rows or columns are shown: "rows 1–20 of 340".
func span(what string, start, end, n int) string {
	if n == 1 {
		return "1 " + strings.TrimSuffix(what, "s")
	}
	if start == 0 && end >= n {
		return fmt.Sprintf("%d %s", n, what)
	}
	return fmt.Sprintf("%s %d–%d of %d", what, start+1, end, n)
}
