-- The database that `fleur export` writes (fleur.export, docs/export.md).
-- EXPERIMENTAL: a change here needs a new schema-version there. Databases
-- are not converted: they are made again from the runs' records.
--
-- Times are UTC, as 2026-12-27T09:30:00.000Z, which SQLite's date functions
-- read. Lists and objects are JSON, for its json functions.

CREATE TABLE run (
  run_id           TEXT PRIMARY KEY,
  name             TEXT NOT NULL,     -- such as brave_curie; unique in a work directory only
  status           TEXT NOT NULL,     -- succeeded, failed, cancelled, running, or stopped (killed)
  error            TEXT,
  document         TEXT,              -- the CWL file
  title            TEXT,              -- its label, or else its file name
  command_line     TEXT,              -- JSON array
  cwd              TEXT,
  workdir          TEXT,
  executor         TEXT,
  container_engine TEXT,
  cache_mode       TEXT,
  resumed_from     TEXT,              -- a run_id, which may not have been exported
  fleur_version    TEXT,
  workflow_hash    TEXT,              -- of the CWL files, scripts, ...: the same for the same version
  workflow_commit  TEXT,              -- the git commit they were at
  workflow_modified INTEGER,          -- 1 if they differed from it
  started_at       TEXT,
  ended_at         TEXT,
  inputs           TEXT,              -- JSON object
  outputs          TEXT               -- JSON object; only of a run that succeeded
);

-- The files a run was given and its final outputs.
CREATE TABLE run_file (
  run_id    TEXT NOT NULL REFERENCES run ON DELETE CASCADE,
  direction TEXT NOT NULL CHECK (direction IN ('input', 'output')),
  position  INTEGER NOT NULL,         -- order in the run's inputs or outputs
  param     TEXT NOT NULL,            -- the workflow's input or output
  class     TEXT NOT NULL,            -- File or Directory
  path      TEXT,                     -- or a URI
  name      TEXT,
  size      INTEGER,                  -- bytes; often unknown for inputs
  checksum  TEXT,                     -- such as sha1$...; usually unknown for inputs
  PRIMARY KEY (run_id, direction, position)
);

-- One row per attempt: a task that was retried has several.
CREATE TABLE task (
  run_id         TEXT NOT NULL REFERENCES run ON DELETE CASCADE,
  task_no        INTEGER NOT NULL,    -- 1, 2, ... in the order they started, as in `fleur trace`
  step           TEXT,                -- without scatter numbers: per_sample/align
  path           TEXT,                -- with them: per_sample/0/align
  tag            TEXT,                -- often the sample
  status         TEXT NOT NULL,       -- succeeded, cached, failed, retried, cancelled, stopped, or
                                      -- submitted, queued or running
  attempt        INTEGER,
  exit_code      INTEGER,
  reason         TEXT,                -- of a failure, such as oom or timeout
  command        TEXT,                -- JSON array, without the container's command; this and
  image          TEXT,                -- the image are unknown if the task was cleaned
  cores          REAL,                -- asked for, as are the next two
  ram_mib        REAL,
  time_limit_sec REAL,
  submitted_at   TEXT,                -- the times are null for a cached task, which didn't run
  started_at     TEXT,
  ended_at       TEXT,
  wall_sec       REAL,                -- measured, as are the next two
  cpu_sec        REAL,
  max_rss_kib    INTEGER,
  job_id         TEXT,
  cache_key      TEXT,
  workdir        TEXT,                -- the same for a cached task and the one it reuses
  PRIMARY KEY (run_id, task_no)
);

-- The files that tasks read and made.
CREATE TABLE task_file (
  run_id      TEXT NOT NULL,
  task_no     INTEGER NOT NULL,
  direction   TEXT NOT NULL CHECK (direction IN ('input', 'output')),
  position    INTEGER NOT NULL,
  param       TEXT NOT NULL,          -- the tool's input or output
  class       TEXT NOT NULL,
  path        TEXT,
  name        TEXT,
  size        INTEGER,
  modified_at TEXT,
  checksum    TEXT,
  PRIMARY KEY (run_id, task_no, direction, position),
  FOREIGN KEY (run_id, task_no) REFERENCES task ON DELETE CASCADE
);

-- The tables of results: those that workflows' .export.yml files name. Each has
-- the columns given there, after
--   run_id        the run
--   file_position the output file: the position of its row in run_file
--   row_no        1, 2, ... in the file
CREATE TABLE result_table (
  name TEXT PRIMARY KEY COLLATE NOCASE
);

-- That a run's results are in a table, even if they are 0 rows.
CREATE TABLE result_load (
  run_id     TEXT NOT NULL REFERENCES run ON DELETE CASCADE,
  table_name TEXT NOT NULL REFERENCES result_table (name),
  output     TEXT NOT NULL,           -- the workflow's output they are from
  rows       INTEGER NOT NULL,
  PRIMARY KEY (run_id, table_name)
);

CREATE INDEX task_file_path ON task_file (path);
CREATE INDEX task_file_checksum ON task_file (checksum);
CREATE INDEX run_file_path ON run_file (path);
CREATE INDEX run_file_checksum ON run_file (checksum);
CREATE INDEX task_workdir ON task (workdir);

-- Which task read a file that which other task of the run made.
CREATE VIEW task_dependency AS
SELECT i.run_id, i.task_no, i.param, o.task_no AS from_task_no, o.param AS from_param, i.path
FROM task_file i
JOIN task_file o ON o.run_id = i.run_id AND o.path = i.path AND o.direction = 'output'
WHERE i.direction = 'input';

-- Which task made each final output. Outputs are copied to the output
-- directory and may be renamed, so they are matched by contents: two tasks
-- that made identical files are both listed.
CREATE VIEW run_output_task AS
SELECT DISTINCT f.run_id, f.param, f.position, f.path, t.task_no, t.param AS task_param
FROM run_file f
JOIN task_file t ON t.run_id = f.run_id AND t.direction = 'output'
 AND (t.path = f.path OR (t.checksum = f.checksum AND t.size = f.size))
WHERE f.direction = 'output';
