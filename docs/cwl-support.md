# CWL support

Fleur implements [CWL v1.2](https://www.commonwl.org/v1.2/), and runs v1.0 and
v1.1 documents too. It passes all 378 tests of the official v1.2 conformance
suite: see the [latest report](https://fleur-cwl.github.io/fleur/conformance/),
which lists every test.

## What's supported

| | |
|---|---|
| **Processes** | `CommandLineTool`, `ExpressionTool`, `Workflow` |
| **Workflows** | sub-workflows, scatter over one or more inputs, `when`, `linkMerge`, `pickValue` |
| **Expressions** | parameter references, and JavaScript with `InlineJavascriptRequirement` |
| **Files** | `secondaryFiles`, `InitialWorkDirRequirement`, `loadContents`, `loadListing`, `format` checks |
| **Running tools** | `ResourceRequirement`, `EnvVarRequirement`, `ShellCommandRequirement`, `ToolTimeLimit`, `NetworkAccess`, `InplaceUpdateRequirement` |
| **Containers** | `DockerRequirement` with `dockerPull` or `dockerImageId`, through Docker or Apptainer |
| **Documents** | `$import`, `$include`, `$graph`, `SchemaDefRequirement` |

## What isn't

- Running an abstract `Operation`, a step with no tool behind it. Fleur loads
  workflows that contain them, but stops before running anything and names the
  abstract steps. A step with a `when` is fine as long as it's skipped.
- `dockerFile`, `dockerLoad` and `dockerImport`. See [Containers](containers.md#limits).
- Input files that aren't on this machine, such as `s3://` or `https://`
  locations. Download them first. (A [tool from a URL](#tools-from-a-url) is
  fine.)
- Comparing file formats through an ontology: a subclass of the declared
  `format` isn't recognised as matching.

## Tools from a URL

A step can run a tool straight from a web address:

```yaml
steps:
  trim:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/<commit>/fastp/fastp.cwl
```

- Name a commit rather than a branch, so the tool can't change under you.
- Fleur keeps a copy in the work directory and uses it if a later download
  fails, so you can resume offline.
- Files the tool refers to by relative path are fetched from beside it.

This works for a step's `run`. The document you start must be a local file.

## Fleur's own extension

Fleur adds one field to CWL, [`fleur:tag`](tags.md), which gives tasks readable
names. Other runners ignore it, so your workflow stays portable.
