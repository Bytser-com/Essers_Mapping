# How the Essers AI Mapping Scripts Work

This guide explains the **provider-independent XML mapping pipeline** in `Mapping_Proposal/scripts/`, with emphasis on what each Python module does. The same prompt and response schema are used for both implemented providers: **Google Gemini (default)** and **Anthropic Claude**.

**Goal:** Use earlier *original → converted* XML examples to propose how a new customer's XML fields map to the common target format, then export the proposals to Excel for **human review**. Structural validation or model confidence cannot prove the mapping is business-correct.

> The repository uses a **shared root `.env`** (`Essers_Mapping/.env`), not `Mapping_Proposal/.env`. `scripts/config.py` reads it automatically for local runs. See [Mapping Proposal README](../README.MD) and [AI_PROVIDER_MIGRATION.md](../AI_PROVIDER_MIGRATION.md) for setup.

## 1. Overall workflow

```text
New customer XMLs                Historical original/converted XML pairs
   data/source/                           data/historical/
         \                                  /
          \                                /
                  xml_parser.py
          - discovers source/target paths
          - selects representative raw XML examples
                          |
                          v
                 prompt_builder.py  <---- prompt.txt
          - combines inventories and raw XML context
                          |
                          v
                   ai/service.py    <---- mapping_schema.json
          - resolves provider/model and reports usage
                          |
                          v
                   ai/factory.py
                          |
                          v
                 ai/retry_policy.py
                 /              \
                v                v
       providers/gemini.py   providers/claude.py
                \                /
                 v              v
               Common AIResponse (ai/response.py)
                          |
                          v
                  mapping_validator.py
                          |
                          v
                   excel_generator.py <---- templates/mapping_template.xlsx
                          |
                          v
              output/runs/<run-name>/mapping_package.xlsx

                  experiment_tracker.py
                    -> output/experiments.csv
                    -> output/experiments/<run-id>.json
```

`main.py` calls `scripts/pipeline.py` to coordinate source selection, prompt generation, batched requests, checkpointing, validation, Excel export and experiment tracking. The frontend/API takes a separate path through the upload watcher but reuses the same mapping pipeline.

`readprompt.py` remains only as a **backward-compatible `run_gemini()` wrapper**; it is not the main API implementation.

## 2. `xml_parser.py` — Read XML files and choose examples

### A. Discover fields in all files

Python scans **all new-customer XML files** to build a list of existing *source paths*. It also scans **all historical converted XML files** to discover existing *target paths*.

A *path* means the location of a particular field in an XML document. For example:

```xml
<Shipment>
    <OrderReference>12345</OrderReference>
</Shipment>
```

The path of `OrderReference` is `/Shipment/OrderReference`.

The field inventory includes each discovered leaf-element or attribute path, the number of times it occurs, which files contain it, and up to three example values. **Occurrence count means appearances, not necessarily the number of distinct files** (because an XML can repeat an item).

A simplified excerpt of the real code:

```python
def record(path, kind, value):
    item = found[(path, kind)]
    item['count'] += 1
    item['files'].add(file.name)
    if value and value not in item['examples'] and len(item['examples']) < 3:
        item['examples'].append(value[:100])
```

### B. Select representative new-customer XMLs

We don't send every complete XML document to the AI provider by default. Python compares their *structure* and prioritizes documents that add new paths or different repetition patterns.

This is the key part of the selection code:

```python
new_paths = len(structural - covered)
score = (new_paths, len(structural), -len(content), file.name)
```

Here:

- `structural` = the paths and repetition patterns in the candidate file.
- `covered` = the structural patterns already represented by selected files.
- `structural - covered` = the patterns this file would add.

For example, if file A contains fields `A, B, C` and file B adds only `D`, another file containing `E, F` may be a better second choice. The algorithm tries to **cover varied structures**, not simply select the largest files. It also respects a character budget for the new-customer examples and does not truncate selected XMLs.

### C. Select historical original/converted pairs

For each historical company (Christeyns, Chugoku, Hempel), Python compares the **original** files in that company's dataset, selects structurally varied originals, and includes each selected original's **matching converted XML**.

```python
pair = pair_by_file[doc['path']]
selected.append({
    'original_xml': doc['xml'],
    'converted_xml': read_raw_xml(pair['converted_file']),
    # ... company and filename details
})
```

It does **not** attempt to discover the mappings between those files. That is the selected model's task.

**Crucial distinction:** Selected documents are sent as **complete raw XML text**. The field inventories are additionally sent as compact JSON indexes. Python does not transform the selected XML into JSON or summarize its business meaning.

## 3. Shared prompt construction and provider adapters

### `prompt_builder.py` — Construct one provider-independent prompt

`build_mapping_contents()` builds a prompt from:

1. The instructions in `prompt.txt`.
2. Source and target field-path inventories from `xml_parser.py`.
3. Selected complete **raw** new-customer XML examples.
4. Selected matched historical **original + converted** XML pairs.

The selected raw XMLs are included as text, while field inventories are represented compactly. Prompt construction does **not** make API requests or decide which provider will be used.

### `ai/service.py` and `ai/factory.py` — Choose and call the model

`run_ai()` loads settings from the repository-root `.env`, selects the provider and model, builds the shared prompt, requests a model response, records token usage, and parses the common JSON envelope.

```text
AI_PROVIDER=gemini       -> ai/providers/gemini.py
AI_PROVIDER=claude       -> ai/providers/claude.py
```

`AI_MODEL` is an optional model override. Otherwise `GEMINI_MODEL` or `ANTHROPIC_MODEL` supplies the model ID. The CLI flags `--provider` and `--model` override these values for a particular run. Each new vendor requires an adapter implementing the common interface in `ai/base.py`.

The provider factory instantiates only the chosen SDK implementation. Gemini uses `google-genai`; Claude uses `anthropic` and requires an independent API key. Mapping Converter's separate AI review still uses Gemini directly.

### `ai/response.py` — Standardize model output

Both adapters return `AIResponse` containing JSON text, token counts where reported, and a truncation flag. The shared parser expects a JSON object with a `mappings` array, for example:

```json
{
  "mappings": [
    {
      "source_path": "/Shipment/OrderReference",
      "target_path": "/Delivery/DELIV_NUMB",
      "rule_type": "DIRECT",
      "confidence": 85,
      "reason": "Both fields appear to identify the delivery."
    }
  ]
}
```

This example is intentionally abbreviated; **the real `mapping_schema.json` defines the complete required fields**. JSON envelope validation happens before `mapping_validator.py` checks allowed paths and rule requirements. The model's suggested relationship may still be wrong despite passing both checks.

The adapters each use their vendor's structured-output mechanism. A provider-specific SDK request is not embedded in `prompt_builder.py` or in `run_ai()`.

### `ai/retry_policy.py` — Handle transient failures

The shared retry policy attempts to recover from transient provider errors such as rate limiting, timeouts and temporary server failures. It respects an API-supplied retry delay when available. Non-retryable configuration or authorization errors fail immediately. The selected provider is responsible for normalizing SDK-specific exceptions into common error types.

### `readprompt.py` — Legacy compatibility only

The original `run_gemini()` entry point remains available to older callers; it delegates to `run_ai(..., provider="gemini")`. New code should use `scripts.ai.service.run_ai()`.

## 4. `mapping_validator.py` — Check the proposals structurally

After the selected provider replies, the validator checks whether the proposed mappings are *structurally plausible*.

For instance, if the selected model proposes:

```text
Source: /Shipment/OrderReference
Target: /Delivery/DELIV_NUMB
```

Python checks whether the source path occurs in the new-customer field inventory and the target path occurs in the discovered target inventory. The names **do not** have to be similar.

A small excerpt of the actual code:

```python
source_paths = {item['path'] for item in source_fields}
target_paths = {item['path'] for item in target_fields}

if target_path not in target_paths:
    rejected.append({'reason': 'Unknown target path', 'proposal': original})
    continue
if source_path and source_path not in source_paths:
    problem.append(f'Source path not found: {source_path}')
```

The validator also checks:

- Whether the rule type is supported (`DIRECT`, `FIXED`, `LOOKUP`, etc.).
- Whether a mapping needing a source path actually has one.
- Whether a `FIXED` mapping includes its fixed value.
- Whether the confidence value is a number between 0 and 100.
- Whether multiple proposals target the same field (flagged for review).

An **unknown target path is rejected**. Other structural problems generally cause the mapping to be **flagged for expert review**. `pipeline.py` can also ask the selected provider to repair omitted or invalid target proposals once.

> The validator checks whether the selected model is referring to **real fields and usable rule structures**. It does **not** establish that the source field is the correct one according to Essers' business rules.

## 5. `excel_generator.py` — Fill the mapping Excel template

The validated Python dictionaries are passed to `excel_generator.py`, which opens:

```text
templates/mapping_template.xlsx
```

The generator knows how to translate mapping information into the worksheet's **named columns**. It creates a dictionary with keys matching the Excel headers; then it reads the headers from the template and writes each corresponding value.

A shortened example based on the actual code:

```python
records.append({
    'Source full path': source,
    'Target field name': target.rsplit('/', 1)[-1],
    'Proposed rule type': m['rule_type'],
    'Confidence %': m['confidence'],
    'Transformation logic': m.get('transformation', ''),
})

headers = [main.cell(2, col).value for col in range(1, 31)]
_write_records(main, headers, records, 3)
```

So the template and generator are connected through **specific header names and worksheet layouts**. The columns are not filled by the AI provider itself. If we substantially change the Excel template's headers or layout, we may also need to update the generator.

The workbook contains mapping proposals and supporting worksheets, including **Review Questions**, **Runtime Field Inventory**, **File Classification**, and **Reference Evidence**. Some Excel cells are intentionally blank when a mapping needs no transformation, condition or lookup—or when the selected model lacks sufficient evidence.

The resulting workbook is saved at:

```text
output/runs/<run-name>/mapping_package.xlsx
```

## 6. `experiment_tracker.py` — Record each execution

This script makes experiments traceable **without adding a full MLOps framework**. When `main.py` performs a run, the tracker records details such as:

- Which provider and model, dataset fingerprint and prompt version were used.
- How many historical pairs and new-customer examples were supplied.
- Number of requested target fields and API attempts/retries.
- Input/output tokens, total duration and any errors.
- Number of proposals, structural issues, rejected proposals and placeholders.
- Which output folder contains the Excel file.

For example, `ai/service.py` emits the following normalized usage event to the tracker after a response (numbers are illustrative):

```python
on_event({
    "type": "usage",
    "input_tokens": 120,
    "output_tokens": 21,
    "total_tokens": 141,
})
```

The event is recorded **before** JSON parsing, because an invalid model response can still incur token usage. API attempts, retries and errors also emit provider-independent events.

The tracker writes **one record per execution**, not one separate experiment per API retry. Retries and API attempts are counted *within* the record. Results are saved centrally:

```text
output/experiments.csv                 # Overview: open in Excel
output/experiments/<run-id>.json       # Detailed record of one execution
```

The central log records technical measurements automatically. **Expert mapping correctness is not measured automatically.** A reviewer must assess the workbook before filling the expert-review fields.

## 7. `main.py` — The coordinator

You normally run **`main.py`**, not the scripts individually. It coordinates selection, provider requests, checkpoints, validation, Excel generation and experiment tracking.

From the `Mapping_Proposal/` folder:

```powershell
# Preview selected examples without contacting the AI provider
python main.py --preview

# Default run: merged JSON from all source XMLs, one historical pair per
# company, all target fields in one request
python main.py

# Increase the context step by step
python main.py --history-pairs 2

# Map all discovered target fields (rather than just the first 10)
python main.py --history-pairs 2 --limit-targets 0
```

`--history-pairs 2` means **two original/converted pairs per historical company**, not two historical pairs total. More examples consume more tokens; keep an eye on model limits and costs.

`main.py` can split target fields into batches and save completed batch responses as **checkpoints**. Checkpoints include the **provider and model** in their job identity: a Claude run never reuses a Gemini checkpoint. If a request fails, rerunning the same command with unchanged inputs and settings can reuse completed batches. The experiment log records this reuse.

## 8. What Python does *not* verify

A mapping can pass all technical checks and still be **wrong for the business**. For example, Nouryon might have several shipment identifiers and Essers might require a specific one under a particular condition. Python can confirm a path exists, but it cannot infer that internal business rule.

That is why **the Excel output is a proposal, not an approved integration**. An Essers expert must review the mapping logic, especially conditions, lookups, transformations, repeating structures and unsupported assumptions.

**In one sentence:** `xml_parser.py` inventories all XML fields → `compact_source.py` merges source XML into one JSON → `prompt_builder.py` assembles context → `ai/service.py` calls the Gemini or Claude adapter → `mapping_validator.py` checks structure → `excel_generator.py` creates the workbook, while `experiment_tracker.py` records the execution.

## 9. Testing provider independence

From `Mapping_Proposal/`:

```powershell
python -m pytest tests/unit/test_ai_providers.py -v
python -m pytest -q
```

The unit tests mock both vendor SDKs and check provider selection, structured-output handling, normalized token usage, and provider-aware checkpoints. They do **not** make a live Claude request. For a live integration test, use an authorized API key and an actually available model ID; start with one target field and keep in mind that even a one-target prompt may contain substantial XML context.

```powershell
# Dry run: no AI API requests
python main.py --preview --limit-targets 2 --batch-size 1

# Small live Gemini integration test
python main.py --provider gemini --limit-targets 1 --batch-size 1 --history-pairs 0
```

`python main.py` reads only XMLs **directly under** `data/source/`. Frontend-uploaded folders named `*.processing` are managed by the incoming watcher and aren't included in a default CLI run. Don't rename or alter active `.processing` folders just to test the CLI; use a separate set of test XMLs in `data/source/`.
