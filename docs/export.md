# Export to a database

!!! warning "Experimental"
    The tables may change in any release, or `fleur export` may be removed. The
    database can be made again from the runs, as long as you keep the work
    directory.

`fleur export` writes runs to a [SQLite](https://sqlite.org/) database, so that
you can ask questions about many runs together: which runs used this file? Which
task made this result, with which container? With a [mapping file](#add-the-results),
it holds the workflow's results too.

```bash
fleur export                       # the latest run
fleur export brave_curie --db lab.db
fleur export --all --db lab.db     # every run in the work directory
```

The database is `fleur.db` unless you choose another with `--db`. It is made if
it isn't there, and otherwise added to, also from other work directories.
Exporting a run again updates what was there about it, so nothing is
duplicated. Runs that failed or are still going can be exported too.

Export runs before you [clean](resume.md#free-up-space) them: the command and
container of a task are read from its directory. What is in the database by then
stays there if you export the run again.

## Add the results

Fleur can't know which of a workflow's outputs are tables of results, or what is
in them. You say so in a file beside the workflow, named after it:
`typing.export.yml` for `typing.cwl`.

```yaml title="typing.export.yml"
tables:
  isolate:                 # the table in the database
    output: summary        # the workflow's output: a CSV or TSV file, or several
    key: [sample]
    missing: [NA, "-"]
    columns:
      sample: text
      sequence_type: text
      gc_percent: real
      bases: {type: integer, from: length}
```

| Setting | |
|---|---|
| `output` | the workflow output to load. Its files need a header; all but those ending in `.csv` are read as tab-separated |
| `columns` | the columns to load, each `text`, `integer` or `real`. With `from`, the file has it under another name. Others are left out |
| `key` | optional: the columns that together identify a row within a run. Empty or repeated keys are an error |
| `missing` | optional: what stands for no value, besides an empty cell. These become `NULL` |

Then export runs as before:

```text
$ fleur export
Exported brave_curie to /home/me/fleur.db
  isolate: 2 rows
```

To keep the file elsewhere, or for a workflow that isn't yours, give it with
`--tables FILE`.

Different workflows can load into the same table, and a new version of a
workflow can add columns to it: rows without a column have `NULL` there. Only
the type of a column can't change. If a column comes to mean something else, give
it another name.

**Only a run's own results are loaded.** An output file that was changed since the
run isn't used. If a later run overwrote it, the copy in the work directory is
read instead.

If the results of a run can't be loaded, `fleur export` says why, and its exit
status is 1. The rest of the run is exported, and results that the database
already had of it stay.

## Ask it something

Use the `sqlite3` command, or anything that opens SQLite files, such as Python,
R or [DB Browser](https://sqlitebrowser.org/).

Which runs used a file?

```sql
SELECT DISTINCT r.name, r.started_at, f.path
FROM run r JOIN task_file f USING (run_id)
WHERE f.direction = 'input' AND f.name = 'sampleA_R1.fastq.gz';
```

Which task made each final output, and with which container?

```sql
SELECT o.param, o.path, t.step, t.tag, t.image
FROM run_output_task o JOIN task t USING (run_id, task_no)
WHERE o.run_id = (SELECT run_id FROM run ORDER BY started_at DESC LIMIT 1);
```

Everything that a file came from, step by step (put its path in the first
`SELECT`):

```sql
WITH RECURSIVE made_by (run_id, task_no) AS (
  SELECT run_id, task_no FROM run_output_task WHERE path = '/data/results/summary.tsv'
  UNION
  SELECT d.run_id, d.from_task_no FROM task_dependency d JOIN made_by USING (run_id, task_no)
)
SELECT r.name, t.task_no, t.step, t.tag, t.image
FROM made_by JOIN task t USING (run_id, task_no) JOIN run r USING (run_id)
ORDER BY r.started_at, t.task_no;
```

The results of a sample over time, and the version of the workflow that each is
from (with the `isolate` table above):

```sql
SELECT r.started_at, r.workflow_commit, r.workflow_modified, i.sequence_type
FROM isolate i JOIN run r USING (run_id)
WHERE i.sample = 'sampleA' ORDER BY r.started_at;
```

What does each step usually need?

```sql
SELECT step, count(*) AS tasks, round(avg(wall_sec)) AS avg_sec,
       round(max(max_rss_kib) / 1048576.0, 1) AS max_gib
FROM task WHERE status = 'succeeded' GROUP BY step;
```

## The tables

| Table | One row for each |
|---|---|
| `run` | run: its status, times, document, command line, inputs and outputs, and the versions of Fleur and the workflow |
| `run_file` | file that a run was given, or gave as a final output |
| `task` | task, and each attempt at one: its step, tag, status, command, container, times, and the CPU and memory it used |
| `task_file` | file that a task read or made |
| `result_load` | results table that a run was loaded into, with its number of rows |

Each results table also has `run_id`, `file_position` (the output file: the
`position` of its row in `run_file`) and `row_no`.

Two views connect them:

| View | |
|---|---|
| `task_dependency` | which task read a file that which other task made |
| `run_output_task` | which task made each final output |

`sqlite3 fleur.db .schema` shows every column, with comments. Some things to
know:

- Times are UTC. Command lines, inputs and outputs are JSON, which SQLite's
  [JSON functions](https://sqlite.org/json1.html) can read:
  `json_extract(inputs, '$.samples[0].id')`.
- `workflow_hash` is the same for two runs if all the workflow's local files were:
  the CWL, and the scripts it refers to. Containers and URLs count as they are
  written, so use fixed versions. If the workflow is in git, `workflow_commit`
  is its commit, and `workflow_modified` is 1 if its files differed from that.
  Runs of Fleur 0.4.1 and older don't have these.
- A run that was stopped is `stopped`. If it was killed so suddenly that it
  couldn't tidy up (`kill -9`, a power failure), it stays `running`.
- A task reused by `--resume` is `cached`, and has no times of its own. It has
  the same `workdir` as the task it reuses.
- Files that Fleur made have a checksum. A run's inputs don't, unless you ran it
  with `--cache deep`, so they are only known by path and size.
- Final outputs are matched with tasks by their contents. If two tasks of a run
  made identical files, both are listed.
- At most 1,000 files are recorded for a task's inputs, and for its outputs.

The database holds command lines, file paths, sample names and input values.
Check that these are fine for whoever will read it.
