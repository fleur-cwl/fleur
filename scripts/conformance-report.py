#!/usr/bin/env python3
"""Turn the results of scripts/conformance.sh into one self-contained HTML page.

Reads junit.xml and badges/ from the results directory. Pass or fail comes from
the badges: junit.xml leaves out failures that have no message, such as
time-outs. Everything taken from the test results is escaped.
"""
import argparse
import datetime
import html
import os
import re
import xml.etree.ElementTree as ET

SUITE_URL = "https://github.com/common-workflow-language/cwl-v1.2/blob"
MARK = {"passed": "✓", "failed": "✗", "unsupported": "–"}
MAX_TEXT = 20000

esc = html.escape


def read_badge(path):
    """{test id: (status, [(label, url), ...])} from one of cwltest's lists."""
    tests, status = {}, None
    with open(path, encoding="utf-8") as f:
        for line in f:
            if m := re.match(r"## List of (\w+) tests", line):
                status = m[1]
            elif m := re.match(r"- \[([^\]]+)\]", line):
                tests[m[1]] = (status, re.findall(r"\[([^\]]+)\]\(([^)]+)\)", line))
    return tests


def read_results(out):
    listed = read_badge(os.path.join(out, "badges", "all.md"))
    tests = []
    for case in ET.parse(os.path.join(out, "junit.xml")).iter("testcase"):
        id_ = case.get("file")
        status, links = listed.get(id_, ("failed", []))
        problem = case.find("failure")
        if problem is None:
            problem = case.find("skipped")
        message = "" if problem is None else problem.get("message") or problem.text or ""
        if status == "failed" and not message.strip():
            message = "No message from cwltest: usually a time-out."
        tests.append({
            "id": id_, "doc": case.get("name") or "", "status": status, "links": links,
            "tags": [t.strip() for t in (case.get("class") or "").split(",") if t.strip()],
            "secs": float(case.get("time") or 0), "message": message,
            "out": case.findtext("system-out") or "", "err": case.findtext("system-err") or "",
        })
    return tests


def duration(secs):
    if secs < 60:
        return f"{secs:.1f}s"
    m, s = divmod(round(secs), 60)
    return f"{m}m {s:02}s"


def plural(n, word):
    return f"{n} {word}{'' if n == 1 else 's'}"


def pre(title, text):
    text = text.strip()
    if not text:
        return ""
    if len(text) > MAX_TEXT:
        text = "[cut]\n" + text[-MAX_TEXT:]
    return f"<h4>{title}</h4><pre tabindex=0>{esc(text)}</pre>"


def source_links(test, suite_dir, rev):
    res = []
    for label, url in test["links"]:
        path = re.sub(r"^(file:(//)?)+", "", url)
        path, _, line = path.partition("#")
        rel = os.path.relpath(path, os.path.realpath(suite_dir))
        if not rel.startswith(".."):
            text = "test" if label == test["id"] else label
            href = f"{SUITE_URL}/{rev}/{rel}{'#' + line if line else ''}"
            res.append(f'<a href="{esc(href)}">{esc(text)}</a>')
    return " · ".join(res)


def test_row(t, args, regressed, is_open=False):
    note = ' <b class="bad">regression</b>' if t["id"] in regressed else ""
    return (
        f'<details class="test" data-status="{esc(t["status"])}" data-tags=" {esc(" ".join(t["tags"]))} "'
        f'{" open" if is_open else ""}>'
        f'<summary><i class="{esc(t["status"])}" title="{esc(t["status"])}">{MARK.get(t["status"], "?")}</i>'
        f'<span><b class="mono">{esc(t["id"])}</b>{note}<br><span class="sub">{esc(t["doc"])}</span></span>'
        f'<span class="n sub">{duration(t["secs"])}</span></summary>'
        f'<div class="body"><p class="sub">{esc(", ".join(t["tags"]))}</p>'
        f'<p>{source_links(t, args.suite_dir, args.suite_rev)}</p>'
        f'{pre("Problem", t["message"])}{pre("Output", t["out"])}{pre("Log", t["err"])}</div></details>')


STYLE = """
:root { color-scheme: light; --page:#f9f9f9; --surface:#fff; --ink:#191919; --ink2:#666; --grid:#e7e7e7;
  --axis:#c2c2c2; --ring:rgba(11,11,11,.1); --wash:rgba(11,11,11,.045); --good:#0a8a1e; --bar:#0aac23; --critical:#dc3c3d;
  --link:#1767bf; --petal:#e8973a; --heart:#5d4a3a; }
@media (prefers-color-scheme: dark) { :root { color-scheme: dark; --page:#0b0b0b; --surface:#191919; --ink:#efefef;
  --ink2:#9c9c9c; --grid:#303030; --axis:#474747; --ring:rgba(255,255,255,.1); --wash:rgba(255,255,255,.06);
  --good:#3ccb52; --critical:#f0605f; --link:#6db1f7; --petal:#ffb454; --heart:#2b303b; } }
* { box-sizing: border-box; }
body { margin:0; background:var(--page); color:var(--ink); font:14px/1.5 system-ui,-apple-system,"Segoe UI",sans-serif; }
main { max-width:1080px; margin:0 auto; padding:28px 24px 64px; }
h1 { font-size:26px; line-height:1.25; margin:0; } h2 { font-size:17px; margin:0 0 10px; }
h4 { font-size:13px; margin:12px 0 0; font-weight:600; } p { margin:0; } a { color:var(--link); }
.mono, pre { font-family:ui-monospace,"SF Mono",Menlo,Consolas,"DejaVu Sans Mono",monospace; font-size:12.5px; }
.sub { color:var(--ink2); } .bad, i.failed { color:var(--critical); } i.passed { color:var(--good); }
.n { text-align:right; white-space:nowrap; font-variant-numeric:tabular-nums; }
header { display:flex; gap:14px; margin-bottom:22px; } header svg { width:38px; height:38px; flex:none; }
.tiles { display:grid; grid-template-columns:repeat(auto-fit,minmax(150px,1fr)); gap:12px; margin-bottom:18px; }
.tile, .card { background:var(--surface); border:1px solid var(--ring); border-radius:10px; padding:14px 18px; }
.tile b { display:block; font-size:24px; line-height:1.3; } .card { margin-bottom:18px; }
.tags { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,420px),1fr)); gap:0 36px; }
.tag { all:unset; box-sizing:border-box; cursor:pointer; display:grid; width:100%;
  grid-template-columns:minmax(0,1fr) 110px 64px; gap:12px; align-items:center; padding:5px 4px; border-bottom:1px solid var(--grid); }
.tag:hover, summary:hover { background:var(--wash); } .tag span { overflow-wrap:anywhere; }
.meter { height:6px; border-radius:3px; background:var(--critical); overflow:hidden; } .meter i { display:block; height:100%; background:var(--bar); }
.controls { display:flex; flex-wrap:wrap; gap:10px; align-items:center; margin-bottom:10px; }
input, select { font:inherit; color:inherit; background:var(--surface); border:1px solid var(--axis); border-radius:6px; padding:6px 10px; max-width:100%; }
.test { border-top:1px solid var(--grid); } .test[hidden] { display:none; }
summary { display:grid; grid-template-columns:18px minmax(0,1fr) auto; gap:8px; padding:7px 4px; cursor:pointer; list-style:none; overflow-wrap:anywhere; }
summary::-webkit-details-marker { display:none; } summary i { font-style:normal; font-weight:700; }
.body { padding:2px 4px 14px 30px; }
pre { margin:4px 0 0; padding:10px 12px; background:var(--wash); border-radius:6px; white-space:pre-wrap; overflow-wrap:anywhere; max-height:360px; overflow-y:auto; }
.about { display:grid; grid-template-columns:max-content minmax(0,1fr); gap:3px 16px; margin:0; } dt { color:var(--ink2); } dd { margin:0; overflow-wrap:anywhere; }
:focus-visible { outline:2px solid var(--link); outline-offset:2px; }
@media (max-width:600px) { main { padding:18px 12px 40px; } .body { padding-left:4px; } .tag { grid-template-columns:minmax(0,1fr) 60px 60px; } }
"""

SCRIPT = """
const $ = id => document.getElementById(id), tests = [...document.querySelectorAll("#tests .test")];
const texts = tests.map(t => (t.querySelector("summary").textContent + t.dataset.tags).toLowerCase());
function show() {
  const q = $("q").value.trim().toLowerCase(), s = $("status").value, g = $("tag").value;
  let n = 0;
  tests.forEach((t, i) => {
    const hit = texts[i].includes(q) && (!s || t.dataset.status === s) && (!g || t.dataset.tags.includes(` ${g} `));
    t.hidden = !hit; n += hit;
  });
  $("shown").textContent = `${n} of ${tests.length} shown`;
}
for (const id of ["q", "status", "tag"]) $(id).addEventListener("input", show);
for (const b of document.querySelectorAll(".tag")) b.addEventListener("click", () => {
  $("tag").value = b.dataset.tag; show(); $("list").scrollIntoView();
});
show();
"""


def render(tests, baseline, args):
    by = {s: [t for t in tests if t["status"] == s] for s in MARK}
    passed, ran = {t["id"] for t in by["passed"]}, {t["id"] for t in tests}
    regressed, newly = (baseline & ran) - passed, passed - baseline if baseline else set()
    n, ok = len(tests), len(passed)
    title = f"All {n} tests pass" if ok == n else f"{ok} of {plural(n, 'test')} pass"

    tags = {}
    for t in tests:
        for tag in t["tags"]:
            tags.setdefault(tag, []).append(t["status"] == "passed")
    tag_rows = "".join(
        f'<button class="tag" data-tag="{esc(tag)}" title="Show these tests"><span>{esc(tag)}</span>'
        f'<span class="meter"><i style="width:{100 * sum(r) / len(r):.1f}%"></i></span>'
        f'<span class="n">{sum(r)}/{len(r)}</span></button>'
        # tags with failures first
        for tag, r in sorted(tags.items(), key=lambda kv: (all(kv[1]), kv[0])))

    def tile(label, value, bad=False):
        return f'<div class="tile"><span class="sub">{label}</span><b{" class=bad" if bad else ""}>{value}</b></div>'

    tiles = [tile("Passed", ok), tile("Failed", len(by["failed"]), by["failed"]),
             tile("Unsupported", len(by["unsupported"]))]
    if baseline:
        tiles += [tile("Regressions", len(regressed), regressed), tile("Newly passing", len(newly))]

    failures = ""
    if by["failed"]:
        rows = sorted(by["failed"], key=lambda t: (t["id"] not in regressed, t["id"]))
        failures = ('<section class="card"><h2>Failed tests</h2>'
                    + "".join(test_row(t, args, regressed, i < 10) for i, t in enumerate(rows)) + "</section>")

    about = [("Fleur", args.version), ("Commit", args.commit), ("Suite", f"CWL v1.2 at {args.suite_rev}"),
             ("Runner options", args.runner_args or "none")]
    if args.run_url:
        about.append(("Workflow run", None))
    about = "".join(
        f"<dt>{k}</dt><dd>" + (esc(v) if v is not None else f'<a href="{esc(args.run_url)}">{esc(args.run_url)}</a>') + "</dd>"
        for k, v in about)
    petals = "".join(f'<ellipse cx="32" cy="14.5" rx="7.2" ry="12" transform="rotate({i * 45} 32 32)" fill="var(--petal)"/>'
                     for i in range(8))
    when = datetime.datetime.now(datetime.timezone.utc).strftime("%d %B %Y, %H:%M UTC").lstrip("0")
    options = "".join(f"<option>{esc(t)}</option>" for t in sorted(tags))
    return f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Fleur CWL conformance</title><style>{STYLE}</style></head><body><main>
<header><svg viewBox="0 0 64 64" aria-hidden="true">{petals}<circle cx="32" cy="32" r="8.5" fill="var(--heart)"/></svg>
<div><h1>{title}</h1><p class="sub">Fleur {esc(args.version)} · CWL v1.2 conformance suite · {when}</p></div></header>
<div class="tiles">{"".join(tiles)}</div>
{failures}
<section class="card"><h2>By tag</h2><div class="tags">{tag_rows}</div></section>
<section class="card" id="list"><h2>All tests</h2><div class="controls">
<input id="q" type="search" placeholder="Search tests" aria-label="Search tests">
<select id="status" aria-label="Result"><option value="">Any result</option>{"".join(f"<option>{s}</option>" for s in MARK)}</select>
<select id="tag" aria-label="Tag"><option value="">Any tag</option>{options}</select>
<span class="sub" id="shown" role="status"></span></div>
<div id="tests">{"".join(test_row(t, args, regressed) for t in tests)}</div></section>
<section class="card"><h2>About this run</h2><dl class="about">{about}</dl></section>
</main><script>{SCRIPT}</script></body></html>
"""


def summary(tests, baseline):
    """A short Markdown version, for a GitHub Actions job summary."""
    passed = {t["id"] for t in tests if t["status"] == "passed"}
    regressed = (baseline & {t["id"] for t in tests}) - passed
    lines = [f"## CWL conformance: {len(passed)} of {len(tests)} tests pass", ""]
    rest = [t for t in tests if t["status"] != "passed"]
    if rest:
        lines += ["| Test | Result | |", "|---|---|---|"]
        lines += [f"| `{t['id']}` | {t['status']} | {'regression' if t['id'] in regressed else ''} |" for t in rest]
    return "\n".join(lines) + "\n"


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("out", help="results directory (target/conformance)")
    p.add_argument("--baseline", help="file listing the tests expected to pass")
    p.add_argument("--suite-dir", required=True)
    p.add_argument("--suite-rev", required=True)
    p.add_argument("--version", default="")
    p.add_argument("--commit", default="")
    p.add_argument("--runner-args", default="")
    p.add_argument("--run-url", default="")
    args = p.parse_args()
    baseline = set()
    if args.baseline and os.path.exists(args.baseline):
        with open(args.baseline, encoding="utf-8") as f:
            baseline = set(f.read().split())
    tests = read_results(args.out)
    for name, text in [("report.html", render(tests, baseline, args)), ("summary.md", summary(tests, baseline))]:
        with open(os.path.join(args.out, name), "w", encoding="utf-8") as f:
            f.write(text)


if __name__ == "__main__":
    main()
