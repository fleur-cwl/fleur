# Export to a database

!!! warning "Experimental"
    The tables may change in any release, or `fleur export` may be removed. The
    database is a copy, so nothing is lost: you can always make it again from the
    runs in the work directory.

`fleur export` writes runs to a [SQLite](https://sqlite.org/) database, so that
you can ask questions about many runs together: which runs used this file? Which
task made this result, with which container?

```bash
fleur export                       # the latest run
fleur export brave_curie --db lab.db
fleur export --all --db lab.db     # every run in the work directory
```

The database is `fleur.db` unless you choose another with `--db`. It is made if
it isn't there, and otherwise added to, also from other work directories.
Exporting a run again replaces what was there about it, so nothing is
duplicated. Runs that failed or are still going can be exported too.

Export runs before you [clean](resume.md#free-up-space) them: the command and
container of a task are read from its directory.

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

What does each step usually need?

```sql
SELECT step, count(*) AS tasks, round(avg(wall_sec)) AS avg_sec,
       round(max(max_rss_kib) / 1048576.0, 1) AS max_gib
FROM task WHERE status = 'succeeded' GROUP BY step;
```

## The tables

| Table | One row for each |
|---|---|
| `run` | run: its status, times, document, command line, inputs and outputs |
| `run_file` | file that a run was given, or gave as a final output |
| `task` | task, and each attempt at one: its step, tag, status, command, container, times, and the CPU and memory it used |
| `task_file` | file that a task read or made |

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
- A task reused by `--resume` is `cached`, and has no times of its own. It has
  the same `workdir` as the task it reuses.
- Files that Fleur made have a checksum. A run's inputs don't, unless you ran it
  with `--cache deep`, so they are only known by path and size.
- Final outputs are matched with tasks by their contents. If two tasks of a run
  made identical files, both are listed.
- At most 1,000 files are recorded for a task's inputs, and for its outputs.

The database holds command lines, file paths, sample names and input values.
Check that these are fine for whoever will read it.
