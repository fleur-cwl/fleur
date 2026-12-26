# Resume and rerun

Fleur records every run in the work directory. When you run a workflow again,
it can reuse any task whose inputs and command haven't changed.

## Resume the last run

Add `--resume` to the command you ran before:

```bash
fleur run --resume workflow.cwl job.yml
```

The plain log marks reused tasks with `↺ … (cached)`, and the summary at the
end counts them: `2 tasks executed, 2 cached`.

To resume from an older run, give its name or id:

```bash
fleur run --resume brave_curie workflow.cwl job.yml
```

Use the same work directory each time. It's `./work` unless you set
`--workdir` or `FLEUR_WORKDIR`.

## Rerun without retyping the command

`fleur rerun` repeats a run with the command line it was started with, and resumes
from it. Start it from the directory where the run was started:

```bash
fleur rerun
fleur rerun brave_curie
```

In the [terminal view](tui.md), `r` does the same for the run on screen.

## Force a step to run again

`--from` runs a step again even though nothing about it changed, along with
whatever depends on its new outputs:

```bash
fleur rerun --from align
```

It accepts patterns, such as `--from 'per_sample/*'`, and can be repeated.

## What makes a task run again

A task is reused only if all of this is the same:

- the tool's description;
- its input values, and the path, size and modification time of its input
  files;
- the command line, environment and container image that result;
- its recorded output files, which must still be there, unchanged.

These don't matter: a step's CPUs, memory or time limit (unless the command
uses them), its tag, and the order of samples in an array. So you can give a
step more memory, or add samples, and keep what's done.

### When files are copied or touched

A copied file has a new modification time, so its tasks run again. To compare
files by content instead, use `--cache deep`. It reads every input file, so
it's slower to start with large data. Use it for both the original run and the
resumed one: tasks recorded in one mode aren't found in the other.

```bash
fleur run --cache deep --resume workflow.cwl job.yml
```

## Free up space

Every task's files stay in the work directory until you delete them.
`fleur clean` does that for the runs you choose:

```bash
fleur clean                     # list the runs and their sizes
fleur clean --older-than 30d    # runs that ended over 30 days ago
fleur clean --keep 5            # all but the last five
fleur clean brave_curie         # one run
```

It shows what it would delete and how much space that frees, then asks. Use
`--dry-run` to only look, or `--yes` in a script.

Some files are kept:

- **Tasks that other runs use**, because a resumed run reused them or a run took
  its input from them.
- **Results that exist only in the work directory.** Add `--results` to delete
  those too. Copies in an `--outdir` are never touched.
- **Runs that may still be going**, and the runs they resumed from. A run that
  was killed can look like one of these: name it to clean it. Make sure it
  isn't still going on another machine, as Fleur can't check that.

Fleur can't know about links to these files from elsewhere, or about runs in
other work directories that use them.

You can still list a cleaned run, and get its report and trace. If you rerun or
resume it, the deleted tasks run again.
