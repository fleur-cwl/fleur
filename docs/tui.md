# Watching a run

`fleur run` shows a live summary while it runs. For more, open `fleur watch`
beside it, or start the run with `--watch`: every step and task, their logs and files, and buttons to filter,
cancel and rerun. It works on finished runs too.

![The terminal view of a running pipeline](assets/tui-dark.png#only-dark){ .shot }
![The terminal view of a running pipeline](assets/tui-light.png#only-light){ .shot }

## Open it

It comes with [Fleur](install.md). While a run is going, or after it has ended,
from the directory you started it in:

```bash
fleur watch                        # the latest run in ./work
fleur watch -w /scratch/ada/work   # in another work directory
fleur watch brave_curie            # one run, by name or id
```

Closing it with `q` doesn't affect the run.

## Start and watch

`--watch` starts a run and opens the view on it:

```bash
fleur run --watch workflow.cwl --samples samplesheet.csv
fleur rerun --watch
```

The run goes on in the background, so it keeps running if you press `q`, close
the terminal or lose your connection. `fleur watch` brings the view back.

To stop the run, press `c`. `Ctrl-C` asks whether to stop it or leave it
running.

If the run has ended when you close the view, you get its errors, and its exit
status. The description of the outputs goes to `outputs.json`, as for any run in
a terminal. What Fleur printed is kept in `run.log`, in the run's directory
under `.fleur/runs`.

## Find your way around

There are three panes:

- **Steps**, with progress and an estimate of the time left. A step that runs
  once per sample is one row.
- **Tasks**, grouped by step. A failed task is moved to the top of its group
  and selected.
- **Details** of the selected task, in tabs: overview, command, output, logs
  and files.

You can click nearly everything: rows, tabs, group arrows, filters and the
search box. Hold shift while dragging to select text.

| key | |
|---|---|
| `↑` `↓`, `j` `k` | select a task |
| `PgUp` `PgDn`, `g` `G` | jump by ten, or to the first or last |
| `enter`, `→` `←` | unfold or fold a group |
| `+` `-` | unfold or fold all groups |
| `/` | search by task name or tag; `esc` clears |
| `f` | show all tasks, or only active, failed or finished ones |
| `t` | group by step or by sample |
| `1`–`6` | switch details tab |
| `v` | open the task's files |
| `s` | show the CWL it comes from |
| `?` | list all the keys |
| `q` | quit |

## Trace where a file came from

In the overview, an input made by another task has a link to it, `↳ from
per_sample/1/trim (sample002)`, and an output links to the tasks that read it.
Click to follow a link; `b` goes back.

## Look at a file

`v` lists the selected task's files: its outputs, its inputs, then the rest of
its work directory. `enter` opens one. You can also click a file in the
overview or the files tab.

CSV and TSV files are shown as tables, also when gzipped (`.csv.gz`). The header
and the first column stay in place while you scroll. Other files are shown as
text, but `t` switches to a table if the lines have tabs or commas, as in VCF
and BED files.

| key | |
|---|---|
| `↑` `↓`, `PgUp` `PgDn`, `g` `G` | scroll |
| `←` `→` | scroll sideways, a column at a time in a table |
| `t` | switch between table and text |
| `esc` | back |

Only the first 4 MB of a file is read, and cells are cut at 40 characters: use
`t` to see them in full.

## See the CWL behind a task

`s` shows where the selected task is defined: its step in the workflow, or in
the sub-workflow it belongs to. Press `s` again for the tool that the step runs,
and `esc` to go back. The rest of the file is dimmed.

It shows the file as it is now, not as it was when the run started, and says
"newer than the run" if it may have changed. Tools given as a URL are shown from
the copy that the run downloaded.

Only steps that run a tool have tasks, so an `ExpressionTool` step can't be
looked up this way.

## Cancel or rerun

| key | |
|---|---|
| `c` | cancel the run, and its SLURM jobs |
| `r` | rerun a finished run, reusing unchanged tasks |
| `R` | the same, but run the selected task's step again regardless |

Each asks you to confirm. A rerun keeps going if you close the terminal view.

## Looking at other runs

`o` lists the runs in the work directory, newest first, with each rerun under
the run it repeated. `enter` opens one. `fleur runs` prints a list without
opening the terminal view.

## Reading the numbers

- **Time**, in the task list, is how long a task has been running, without its
  wait in the queue. It's blank while a task waits; the overview says how long
  it has waited. For a group it counts from when its first task began to run.
  In the steps pane, time is counted from the start of the step, waits
  included.
- **CPU** is an average: `100%` means one core kept busy.
- **Memory** is the most the task used. CPU and memory appear when a task ends,
  and aren't measured under Docker.
- **`~4m left`** assumes the remaining tasks take as long as the finished ones.
  A `+` means there are steps still to start, so it will take longer.

## In tmux

It works in tmux and screen, including old versions. If the colours look
coarse and your terminal supports true colour, add this to `~/.tmux.conf`:

=== "tmux 3.2 or newer"

    ```text
    set -ga terminal-features ',*:RGB'
    ```

=== "older"

    ```text
    set -ga terminal-overrides ',*:Tc'
    ```
