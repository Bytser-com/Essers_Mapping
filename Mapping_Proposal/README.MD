# H.Essers — AI XML Mapping Proposal

**Goal:** Use examples of previous customer XML conversions and raw XML messages from a new customer to generate proposed source-to-target mappings. A configurable AI provider (Google Gemini or Anthropic Claude) returns structured proposals, which the service validates and exports to the **existing Excel mapping template** for an integration specialist to review.

This is a **proposal generator**, not an executable XML converter. **Every proposed mapping requires human approval.** Structural validation does not establish business correctness.

> **Sprint 3 provider integration:** `AI_PROVIDER` selects the backend; `AI_MODEL` optionally overrides its model. Gemini remains the default. Claude uses a separate `ANTHROPIC_API_KEY`. See [AI_PROVIDER_MIGRATION.md](AI_PROVIDER_MIGRATION.md) for architecture, configuration and limitations. **Mapping Converter's separate Excel review still uses Gemini.**

## What happens when you run it?

1. **Python discovers paths.** It reads new-customer XMLs from `data/source/` (or an explicitly selected upload directory in the API workflow), matches historical `Original`/`Converted` XML pairs in `data/historical/`, and builds source and target field inventories.
2. **Python selects complete examples.** It chooses representative raw customer XML documents and matched historical original/converted pairs. It passes their **raw XML text** to the model, plus compact JSON field inventories; it does not convert the selected XML documents to JSON.
3. **The selected AI provider proposes mappings.** Gemini or Claude analyzes the same shared prompt and produces the common mapping JSON structure with paths, rules, transformations, conditions, and open questions.
4. **Python validates and exports.** The validator checks recognized paths and rule structure; the Excel generator writes proposals into `mapping_package.xlsx`, preserving the mapping template.

**Important:** Python scans **all** XML files to assemble field-path inventories, but the AI receives only selected complete XML examples plus those inventories. Selecting more examples increases context usage but does not guarantee higher mapping quality. The providers are called for inference; the service does not fine-tune or train them.

## Project folders

```text
Mapping_Proposal/
├── api.py                  HTTP API (FastAPI): creates the app, registers routers/, starts the upload watcher
├── main.py                 Command line: reads the options and calls scripts/pipeline.py
├── prompt.txt              Shared mapping instructions (provider-independent)
├── mapping_schema.json     Common structured response schema
├── AI_PROVIDER_MIGRATION.md  Provider migration and configuration notes
├── requirements.txt        Python packages to install
├── routers/                HTTP endpoints, one file per resource (thin: they call services/)
│   └── upload.py           POST /upload – the XML files from the Home page
├── services/               Business logic used by the API and the command line
│   ├── proposals.py        Read/write proposals on the shared storage (SFTP share)
│   ├── proposal_runner.py  Run the AI for one proposal and keep its status up to date
│   ├── incoming_watcher.py Start the AI automatically for every complete upload
│   ├── storage.py          Connection to the shared SFTP server (or a local stand-in folder)
│   └── jobs.py             (to do) job status for API runs
├── scripts/                The AI pipeline and the shared basics (config, errors, models)
│   ├── __init__.py
│   ├── pipeline.py         The complete workflow: preview_mapping() and run_mapping()
│   ├── config.py           Project paths and settings from ../.env (shared repo root)
│   ├── models.py           Settings and result data structures
│   ├── errors.py           Clear error types instead of crashes/tracebacks
│   ├── xml_parser.py       Reads XML, discovers valid paths, matches historical pairs
│   ├── prompt_builder.py  Builds one shared prompt for every AI provider
│   ├── ai/                 Provider-independent inference layer
│   │   ├── base.py         Common provider protocol
│   │   ├── service.py      Prompt dispatch and usage reporting
│   │   ├── factory.py      Select provider adapter
│   │   ├── response.py     Shared response format and JSON parsing
│   │   ├── retry_policy.py Shared transient-error retry behavior
│   │   └── providers/
│   │       ├── gemini.py   Google Gemini SDK adapter
│   │       └── claude.py   Anthropic Claude SDK adapter
│   ├── readprompt.py       Legacy compatibility wrapper
│   ├── mapping_validator.py  Flags unknown source/target paths or invalid rule types
│   ├── excel_generator.py  Fills the original mapping Excel template
│   └── experiment_tracker.py  Writes the experiment log
├── tests/                  unit/, integration/, api/ and fixtures/ (small test XML, in Git)
├── data/
│   ├── source/             Original XML files from the NEW customer (currently Nouryon)
│   └── historical/
│       ├── christeyns/    Matched *_Original.xml and *_Converted.xml
│       ├── chugoku/       Matched *_Original.xml and *_Converted.xml
│       └── hempel/        Matched *_Original.xml and *_Converted.xml
├── templates/
│   └── mapping_template.xlsx
└── output/
    ├── experiments.csv      One row per actual execution (open in Excel)
    ├── experiments/        Detailed JSON record for each execution
    │   ├── 20261029T120000_abcd1234.json
    │   └── ...
    └── runs/               Excel packages, proposals and resumable checkpoints
```

**Which files are where?** The example dataset used in local development contains 100 Nouryon original XMLs and 400 matched historical pairs (100 Christeyns, 150 Chugoku, 150 Hempel). You do **not** need to manually split historical originals and converted files into different folders. A pair is matched by the common filename stem, e.g. `Outbound_Hempel_001_Original.xml` with `Outbound_Hempel_001_Converted.xml`.

### What each Python file does (in normal language)

| File | What it does | What it does **not** do |
|---|---|---|
| **main.py** | Reads the command-line options and prints the result | Contains no workflow logic (that is in `scripts/pipeline.py`) |
| **scripts/pipeline.py** | Finds the data, chooses how many examples to send, runs batches, and saves results. Can also be called from an API | Does not decide which business fields should map |
| **scripts/config.py**, **models.py**, **errors.py** | Central settings from the repository-root `.env`, settings/result structures, and normalized errors | Contain no mapping logic |
| **scripts/xml_parser.py** | Reads XML files, remembers field paths, matches each historic original to its converted partner, selects complete examples | Does not infer mapping rules |
| **scripts/prompt_builder.py** | Builds the shared prompt from field inventories and raw XML examples | Does not call a model |
| **scripts/ai/service.py**, **factory.py** | Select the provider, generate a response, record usage, and parse the common JSON format | Contain no vendor-specific HTTP calls |
| **scripts/ai/providers/gemini.py**, **claude.py** | Implement provider-specific SDK requests and normalize token usage/errors | Do not decide the business mapping |
| **scripts/ai/retry_policy.py**, **response.py** | Handle transient API failures and validate the common response envelope | Do not judge mapping accuracy |
| **scripts/readprompt.py** | Preserves the legacy `run_gemini()` entry point for callers | Is not the primary provider implementation |
| **scripts/mapping_validator.py** | Checks that paths and rule types are valid; flags suspicious structural output | Cannot prove a mapping is correct for Essers |
| **scripts/excel_generator.py** | Places *proposals for review* into the Excel template, with review questions and field inventories | Does not execute the mappings |
| **scripts/experiment_tracker.py** | Writes the experiment log automatically after each run | Does not assess mapping correctness or send data anywhere |
| **prompt.txt**, **mapping_schema.json** | Shared mapping instructions and structured response schema for both providers | Do not select or authenticate a provider |

## First-time setup (Windows / VS Code)

1. Open a terminal in **`Mapping_Proposal/`**, which is inside the `Essers_Mapping/` repository. Ensure Python (3.11 or later) is available.
2. Create and activate a local virtual environment if needed:

   ```powershell
   python -m venv .venv
   .\.venv\Scripts\Activate.ps1
   ```

3. Install dependencies, including the Gemini and Claude SDKs:

   ```powershell
   python -m pip install -r requirements.txt
   ```

4. The project uses **one shared, Git-ignored `.env` in the repository root** (`Essers_Mapping/.env`). Create it from the root `.env.example` **only if you do not already have one**:

   ```powershell
   if (-not (Test-Path ..\.env)) { Copy-Item ..\.env.example ..\.env }
   ```

   `scripts/config.py` loads `../.env` via `python-dotenv` for local runs. You do not need a second `Mapping_Proposal/.env` or to source the file in PowerShell. Deployment-injected environment variables take precedence.

5. Configure the relevant settings in the **root** `.env` (the `export` syntax shown in `.env.example` is supported):

   ```dotenv
   # Provider selection: gemini (default) or claude
   export AI_PROVIDER="gemini"
   export AI_MODEL=""  # optional override; empty uses provider-specific model
   export AI_TIMEOUT_MS="120000"
   export AI_MAX_ATTEMPTS=""  # optional override

   # Gemini
   export GEMINI_API_KEY="your-key"
   export GEMINI_MODEL="gemini-3.5-flash-lite"

   # Claude (only needed to make real Claude API calls)
   export ANTHROPIC_API_KEY=""
   export ANTHROPIC_MODEL=""
   export ANTHROPIC_MAX_OUTPUT_TOKENS="8192"
   ```

   For Claude, set `AI_PROVIDER="claude"`, provide an authorized `ANTHROPIC_API_KEY`, and set `ANTHROPIC_MODEL` or `AI_MODEL` to a **model ID available to your API account**. A Claude chat subscription alone is not an Anthropic API key. Keep all real credentials out of Git.

### Provider selection and CLI overrides

You can select a provider or model without editing `.env`:

```powershell
# Uses root .env (Gemini by default)
python main.py --preview --limit-targets 2 --batch-size 1

# Small live Gemini integration test (still sends a substantial prompt)
python main.py --provider gemini --limit-targets 1 --batch-size 1 --source-samples 1 --history-pairs 0

# Claude: requires a configured Anthropic API key and a valid model ID
python main.py --provider claude --limit-targets 1 --batch-size 1 --source-samples 1 --history-pairs 0

# Explicit model override for the selected provider
python main.py --provider gemini --model YOUR_MODEL_ID --limit-targets 1
```

The provider factory currently supports **Gemini and Claude**. It is extensible, but a new provider requires a new adapter, not merely a different `AI_PROVIDER` string. The provider and model are part of the checkpoint signature, preventing cross-provider checkpoint reuse.

### Credentials in CI/CD and Kubernetes

The existing deployment configuration provides Gemini credentials through the GitHub Actions secret `GEMINI_API_KEY` and the Kubernetes Secret `gemini-api`. Testing and Production may use a shared repository secret or environment-specific secrets. Environment-injected values override local `.env` values.

**Claude is implemented in the Python service but not automatically enabled in the existing Kubernetes deployment.** To deploy Claude, configure `AI_PROVIDER`, a model ID and a protected `ANTHROPIC_API_KEY` through the appropriate Deployment/Secret mechanism; review deployment wiring and permissions first. Mapping Converter still uses its own `GEMINI_REVIEW_MODEL`/`GEMINI_API_KEY` settings.

### Automated tests

From `Mapping_Proposal/`:

```powershell
python -m pytest tests/unit/test_ai_providers.py -v
python -m pytest -q
```

The provider unit tests mock SDK responses and do not require API credentials. A live Gemini mapping request has been exercised after the refactor; **the Claude adapter still needs a real API integration test** before treating Claude as production verified.

## Your first mapping proposal

**Step A — Preview without making an AI API request:**

```powershell
python main.py --preview
```

This prints how many files are present, which raw examples would be sent, and an approximate prompt size. It doesn't create a workbook.

**Step B — Create a mapping package:**

```powershell
python main.py
```

This uses the defaults: **1 historical pair per company** (3 pairs total), **2 raw new-customer XML examples**, and **10 requested target fields in one batch**.

For a more informative initial mapping of delivery items rather than the alphabetically first target fields, use:

```powershell
python main.py --target-segment E1BPOBDLVITEM --limit-targets 10
```

Look for a final line starting with `Created Excel:`. The workbook lives in a subfolder under `output/runs/`.

### Gradually provide more examples to the selected provider

You can change **two numbers** without editing any Python files:

| Experiment | Command | What the selected model receives |
|---|---|---|
| **Small start** | `python main.py --history-pairs 1 --source-samples 2` | 1 pair from each of the 3 companies; 2 raw new-customer XMLs |
| **A little more history** | `python main.py --history-pairs 2 --source-samples 2` | 2 pairs from each company (6 total); 2 raw new-customer XMLs |
| **More customer examples** | `python main.py --history-pairs 2 --source-samples 4` | 6 historical pairs; 4 raw new-customer XMLs, if they fit the raw-XML budget |
| **All target fields** | `python main.py --history-pairs 1 --source-samples 2 --limit-targets 0` | 3 historical pairs and 2 customer XMLs for every target batch; all target paths requested |

Add `--preview` to **any** command to check the size and selected files before consuming AI API quota. More examples increase context and token usage; **they do not guarantee better mapping quality**. Compare the Excel proposals with expert judgment.

**Other useful options:**

- `--batch-size 5` maps five target fields per API call (more calls, smaller responses).
- `--target-segment E1BPOBDLVITEM` focuses on target delivery-item fields.
- `--max-source-chars 400000` increases the combined size allowance for the *complete* raw customer XML examples. The program never sends half of a document; it selects fewer if necessary.
- `--provider gemini|claude` selects a configured provider; `--model MODEL_NAME` overrides the model for that run.
- `python main.py --help` lists every option.

**Example with a bigger XML allowance:**

```powershell
python main.py --history-pairs 2 --source-samples 4 --max-source-chars 400000 --limit-targets 10 --preview
```

**How many files does the AI actually see?** The preview reports `Raw customer XMLs provided to AI` and `Matched historical pairs provided to AI`. It does **not** receive all 400 historical pairs unless you explicitly choose a very large number—which may exceed your API limits.

## Output and resuming an interrupted run

Each unique set of files and settings gets its own folder, for example:

```text
output/runs/history1_source2_targets10_ab12cd34/
├── mapping_package.xlsx       The actual mapping review workbook
├── mapping_proposals.json     Selected provider's proposals after validation
├── rejected_proposals.json    Invalid target entries, if any
├── validation_issues.json     Structural warnings, if any
├── run_info.json              Exactly what was sent and which settings were used
└── checkpoints/              Saved completed batches
```

If the selected provider is temporarily unavailable (for example **503**) or rate-limited (**429**), completed batches remain checkpointed. **Rerun the exact same command** and it will resume where it left off. Daily quotas may require waiting for a quota reset or changing your API plan. Increasing the number of examples can make a single request too large for your quota; use `--preview` before experimenting.

If `mapping_package.xlsx` is open in Excel during a rerun, close it before saving. The generator can also use a `_new.xlsx` fallback filename.

## Experiment tracking (automatic; no separate command)

Every normal `python main.py ...` execution records **one row** in `output/experiments.csv`. This file can be opened in Excel and is kept **only on your computer**, not on GitHub. The same information is also saved as an individual JSON record in the **central `output/experiments/` folder** (not inside `runs/`). Both files remain outside Git. Each record contains `run_folder` and `workbook_path` to link it to the corresponding mapping output.

**What it records automatically:**

| Column / group | Plain-English meaning |
|---|---|
| `run_id`, `started_utc`, `finished_utc`, `status` | Which execution, when it happened, and whether it completed |
| `provider`, `model` | Which AI provider and model were selected |
| `dataset_version` | First 12 characters of a content fingerprint across **all source and historical XML files**; changes if any XML content/file path changes |
| `prompt_sha256`, `code_version` | Fingerprints of the prompt and the project code/template, so changes can be traced |
| `history_pairs_per_company`, `historical_pairs_sent`, `source_samples_sent` | Exactly how many complete historical pairs and customer files were supplied |
| `targets_requested`, `batch_size`, `batches_total`, `batches_restored` | What was mapped and whether cached checkpoints were reused |
| `api_attempts`, `api_retries`, `api_errors` | How many AI API attempts, retries and errors occurred |
| `input_tokens`, `output_tokens`, `total_tokens` | API-reported token usage tracked for the resumable job, including repair requests; execution-specific token totals are recorded separately |
| `duration_seconds` | Runtime in seconds, including local XML processing and Excel export |
| `mapping_rows`, `placeholders`, `rejected_proposals`, `structural_issues` | Output completeness and basic structural checks, **not mapping accuracy** |
| `workbook_path` | Location of that experiment's Excel result |
| `expert_review_status` | Starts as `pending`; a human reviewer may update it after reviewing the Excel |

No raw XML, API key or full AI prompt is copied into the tracking CSV or JSON file. An error entry records only the error type, stage and HTTP code (if available), not the API's full error text.

### A practical experiment sequence

Run a small experiment first:

```powershell
python main.py --history-pairs 1 --source-samples 2 --target-segment E1BPOBDLVITEM --limit-targets 10
```

Then increase only the historical evidence:

```powershell
python main.py --history-pairs 2 --source-samples 2 --target-segment E1BPOBDLVITEM --limit-targets 10
```

Open `output/experiments.csv` in Excel. The two rows show the **settings**, **tokens**, **time**, **API reliability**, and **workbook locations** side by side. Open both mapping workbooks to assess **which one offers more useful mapping proposals**. A stronger experiment keeps the model, target segment and number of target fields the same while varying just one setting.

**After an Essers expert reviews the workbook:** You can manually fill the review columns in `experiments.csv` (`expert_review_status`, `expert_correct`, `expert_partial`, `expert_incorrect`, `expert_unverifiable`, `expert_acceptance_rate`). Suggested acceptance rate: `100 × correct / (correct + partial + incorrect)`; exclude unverifiable cases from the denominator, and leave the rate blank if no proposals have been reviewed. Use the same review criteria each time. The program intentionally **does not invent an accuracy percentage** from confidence scores or structural validation. Human review edits to the CSV aren't reflected in the original per-run JSON snapshot.

**Existing experiment records:** If you already ran the earlier tracking version, its JSON records will stay under `output/runs/<run-name>/experiments/`. This update puts **new** records in `output/experiments/`; it does not move or delete older files. Your existing `output/experiments.csv` remains unchanged and continues to accumulate records. To move old records into the central folder manually (optional), run from `Mapping_Proposal/` in PowerShell:

```powershell
New-Item -ItemType Directory -Force output/experiments | Out-Null
Get-ChildItem output/runs -Recurse -Filter *.json | Where-Object { $_.Directory.Name -eq "experiments" } | Move-Item -Destination output/experiments
```

This moves only experiment JSON records and leaves all run mapping packages/checkpoints alone. The old `experiments/` directories may remain empty; they can be deleted manually if desired.

**Preview and resume details:**

- `python main.py --preview` does not call an AI provider and **does not add** an experiment row.
- If a batch was completed previously, running the **same command** restores its checkpoint. A new invocation row will appear with `batches_restored > 0` and possibly `api_attempts = 0`, because no new provider inference was performed. **Do not interpret a cached run as a new experiment.**
- If a run fails while calling the AI provider, it is logged with `status=failed` and its completed batches are still safe. The next run can resume.
- Dataset and prompt hashes are content fingerprints, not a secure data-storage or dataset-approval system. Keep the XMLs in approved storage and out of Git.
- The CSV is a simple local log. Teammates running on separate computers each have their own `output/experiments.csv` unless you deliberately combine their records.

## Using the tool for another customer

1. Back up or archive the current `data/source/` XMLs somewhere outside the project.
2. Put the **new customer's ORIGINAL XML files** into `data/source/`.
3. Keep `data/historical/` unchanged; those are previous conversions the selected model can use as examples (not training).
4. Run `python main.py --preview`, then `python main.py` (or adjust the evidence counts).
5. Have an Essers integration specialist review the generated Excel before anyone implements a mapping.

To add another historical company later, create `data/historical/company_name/` and put its matching `*_Original.xml` and `*_Converted.xml` documents there. Missing or duplicate partners produce an explicit error rather than being silently ignored.

## What to check in the Excel

Open **Mapping Proposal** first. Check whether the source field actually represents the target's business meaning, and whether qualifiers, date/time conversions, quantity units, repeating item/partner loops and constants have been described correctly. The **Review Questions** sheet collects ambiguities. **Reference Evidence** lists which historic XML pairs were shown to the selected model; it does not claim those pairs are expert-verified mappings.

**No valid path error** means only that the proposed source/target paths exist. It does **not** prove a mapping is semantically correct. A higher confidence score is not a measured accuracy rate. The tool cannot invent undocumented customer-specific rules, so human review is always required.

## Privacy and teamwork

Only use XML files that Essers explicitly authorizes for external AI processing. The local sample dataset is scrambled; do not substitute real personal or confidential customer data without approval. `.env` is ignored by Git. The `.gitignore` excludes the entire `data/` and `output/` folders from Git; datasets, generated workbooks and experiment logs stay local.

Your teammates need Python, the service dependencies, an authorized API key for the selected provider, and access to approved example data. The Mapping Proposal service also exposes a FastAPI backend used by the frontend and the incoming-upload watcher.

## API and proposal storage

`api.py` creates the FastAPI app; the endpoints live in `routers/` (`routers/upload.py`). The overview on the Home page (`GET /proposals`) is served by Version_Control, which reads the `proposal.json` files this service writes on the SFTP share.

| Endpoint | Returns |
|---|---|
| `GET /health` | `{"status": "ok"}` |
| `POST /upload` | stores the uploaded XML files of one customer, the AI run then makes the proposal |

The `proposal.json` of one version:

```json
{"customer": "Voorbeeldbedrijf A", "uploaded_at": "2026-10-22T14:05:00+02:00",
 "status": "AI_GENERATING", "ai_status": "RUNNING"}
```

`status` is one of `AI_GENERATING`, `READY_FOR_REVIEW`, `IN_REVIEW`, `AI_CHECKING_REVIEW`, `RETURNED`; `ai_status` is `RUNNING`, `FAILED` or `null`. The frontend shows the Dutch labels.

**Where the data comes from.** Each version of a proposal is a folder with a `proposal.json` (layout and format: see `services/proposals.py`):

```text
<shared storage>/proposals/<customer-folder>/v<version>/<proposal-type>/proposal.json
```

- The proposals are stored on an SFTP server, in `<SFTP_SHARED_PROPOSALS_DIR>/<customer>/v<N>/<proposal-type>/`. This service connects to it directly over SFTP (`services/storage.py`, with paramiko). `/Proposals` is also the folder the Version_Control service reads, so both services find the same files. The folder name can be configured with `SFTP_SHARED_PROPOSALS_DIR`.
- In Kubernetes the settings come from the `common-config` ConfigMap and the `sftp-shared-credentials` Secret (`SFTP_SHARED_HOST=sftp-shared`). Later the SFTP server at Essers will be used: then only these settings change. Because those servers are not always reachable, **locally SFTPGo runs in Docker** (`Scripts/docker-compose.sftp.yml` from repo root):

  ```powershell
  docker compose -f ../Scripts/docker-compose.sftp.yml up -d
  ```

  and in `.env`:

  ```text
  SFTP_SHARED_HOST=localhost
  SFTP_SHARED_PORT=2222
  SFTP_SHARED_USER=shareduser
  SFTP_SHARED_PASSWORD=devpassword
  SFTP_SHARED_PROPOSALS_DIR=/Proposals
  ```

  The Docker SFTP server stores data in its configured volumes; do not assume files are under the service-local `data/` directory. `pytest -m integration` tests against it (skipped when it is not running).
- Without `SFTP_SHARED_HOST` (no Docker) the local folder `data/sftp-shared/proposals/` is used instead. Fill it with example data: `python ../Scripts/seed.py` (from `Mapping_Proposal/`).
- When the SFTP server cannot be reached, uploads wait in the source folder until it is back.

**Run locally** (from repository root):

```powershell
python -m pip install -r Mapping_Proposal/requirements.txt
python Scripts/seed.py
cd Mapping_Proposal
uvicorn api:app --reload --port 8000
```

Open http://localhost:8000/docs to try the endpoints. When the Vite frontend calls the API directly, add `CORS_ORIGINS=http://localhost:5173` to `.env`.

### AI status in the overview

Run the AI for a customer with `--customer`; the run is then registered as a proposal on the shared storage:

```powershell
python main.py --customer "Voorbeeldbedrijf A"
```

- Start: a new version folder appears with status `AI_GENERATING` / `RUNNING` ("AI maakt voorstel" / "Bezig").
- Success: `READY_FOR_REVIEW` ("Klaar om na te kijken"); the Excel is saved next to it as `MProposal-<Klant>_V<N>.xlsx` (e.g. `MProposal-Brunos_V2.xlsx`).
- Failure or Ctrl+C: `ai_status` becomes `FAILED` ("Mislukt"), with a short `error` in `proposal.json`.

The frontend refreshes the list every 2 seconds while a proposal is "Bezig" and for 30 seconds after an upload. Only the Excel goes to SFTP; the XML files are not copied there. See `services/proposal_runner.py`.

### Uploading (POST /upload)

The Home page sends the customer name, proposal type and all chosen XML files in one request (`customer_name` + `proposal_type` + `files`, multipart). `routers/upload.py` stores them together in a new folder in the source folder (`data/source/<YYYYMMDD-HHMMSS>_<customer>_<random>/`) and writes `upload.json` last, so the watcher below starts the AI. The `proposal_type` parameter is case-insensitive, normalized to lowercase, and stored on the SFTP server in lowercase (e.g. `/Proposals/<customer>/<version>/<proposal_type>/`).

Checks before anything is stored (`services/upload_files.py`, user story 292):

- Only the allowed file types are accepted (`UPLOAD_ALLOWED_EXTENSIONS`, default `.xml,.json,.edi`), and the content must match the type: well-formed XML, valid JSON, or an EDI interchange that starts with `UNA`/`UNB` (EDIFACT) or `ISA` (X12). The AI pipeline reads only XML until user story 278 adds the JSON and EDI parsers; the upload checks then stay the same.
- Limits per upload: `UPLOAD_MAX_FILES` (default 50), `UPLOAD_MAX_FILE_BYTES` (default 25 MiB) and `UPLOAD_MAX_TOTAL_BYTES` (default 45 MiB, below the 50 MB of the frontend proxy and the ingress). A file that is too large gives HTTP 413.
- File names: only the last part of the name is kept; empty, hidden, reserved or too long names, names with characters such as `<>:"|?*`, and the same name twice (upper or lower case) are refused.
- The files are copied to disk in chunks of 64 KiB, first into a hidden folder in the source folder (the watcher skips it). Only when all checks pass and the proposal exists on SFTP is that folder renamed to the upload folder. A rejected or half-failed upload leaves nothing behind.
- Every refusal gives HTTP 400 or 413 with a message that starts with `Upload mislukt:`; the frontend shows it on the Home page.
- The extension is stored in lower case (`ORDER.XML` becomes `ORDER.xml`), because the pipeline looks for `*.xml`. A staging folder that a crashed upload left behind is removed by the next upload after one hour.
- Until user story 278 adds the JSON and EDI parsers, an upload with only JSON or EDI files is moved to `failed/` by the watcher and its proposal is shown as failed, so the customer and type are not blocked.

### Automatic AI start for uploads

While the API runs (`uvicorn api:app`), a watcher checks the source folder (`data/source/`) every second and starts the AI for every complete upload, without any command. Agreement with the upload story:

```text
data/source/<upload-id>/           one new folder per upload (INCOMING_DIR overrides data/source/)
    order_1.xml, order_2.xml       one or more XML files
    upload.json                    written LAST: {"customer": "Ostavel"}
```

- All XML files of one upload together give one proposal for that customer. The row appears on Home at once ("AI maakt voorstel"); the AI handles uploads one after another (a queue, oldest first). Uploads that arrive while the AI is busy get their row right away and join the end of the queue.
- When the proposal is ready, uploaded files are deleted (the Excel is on SFTP). An upload that exhausts retries or fails permanently is moved to `failed/` with an `error.txt` for diagnosis.
- Temporary AI failures are retried with their existing checkpoints (the upload waits as `<upload-id>.retry`); permanent failures are marked failed.
- Settings in `.env`: `INCOMING_DIR`, `WATCH_INCOMING=0` (turn off), `INCOMING_POLL_SECONDS` (default 1), `AI_LIMIT_TARGETS` (target fields per proposal, default 10, 0 = all), `UPLOAD_HEARTBEAT_SECONDS` (default 15) and `UPLOAD_STALE_SECONDS` (default 120, at least 60 because a shared NFS volume may show changes up to a minute late; see below).

**Several replicas (story IT2627T06-288).** Every replica runs a watcher on the same shared folder. The folder name says who may touch an upload, and every change of owner is one atomic rename, so exactly one worker wins:

| Folder | Meaning |
| :--- | :--- |
| `<upload-id>` | complete upload, free to claim |
| `<upload-id>.<token>.processing` | owned by the worker that claimed it (new token per claim) |
| `<upload-id>.retry` | waiting for a retry; any worker may claim it when it is due |

- A worker claims only the upload it starts now, not the whole queue: replicas share a burst of uploads, and a worker whose AI call hangs keeps no other upload waiting. New uploads still get their row on Home at once.
- The owner writes `worker_heartbeat.json` into its uploads every `UPLOAD_HEARTBEAT_SECONDS`. Another worker never starts an upload whose heartbeat still changes.
- A worker that sees the heartbeat of a `.processing` folder unchanged for `UPLOAD_STALE_SECONDS` (measured with its own clock, so the clocks of the pods do not matter) assumes the owner crashed or restarted, takes the upload over and resumes it from its checkpoints. That counts as an attempt (`AI_RETRY_MAX_ATTEMPTS`), so an upload that keeps crashing a worker ends in `failed/`.
- Checkpoints are found again after a new claim: the pipeline identifies upload files by upload id and file name, not by the folder name.
- Only one upload may reuse the version of a failed proposal: the first one leaves a marker in `<INCOMING_DIR>/.reuse-claims/`; another upload at the same moment gets a new version.
- The incoming folder must be shared by all replicas and support atomic renames (in Kubernetes the RWX staging volume, Linux). On Windows two renames of the same folder can both succeed; a worker then notices at its first heartbeat that its folder is gone and gives the upload up, so local tests with several workers still handle every upload once.
- A worker that lost its upload (it stood still longer than `UPLOAD_STALE_SECONDS` and another worker took over) stops before its next AI batch and saves nothing; the new owner continues from the checkpoints.
- A worker never keeps an upload it is not working on: after an unexpected error its claimed uploads become `.retry` again. A `<upload-id>.processing` folder of the previous version (without heartbeat) becomes a `.retry` with its schedule kept.
- Without the API: `python -m services.incoming_watcher` (keep watching) or `--once`.

**Kubernetes:** the container's root filesystem is read-only, so `INCOMING_DIR` is set to `/tmp/source` in `mapping-proposal.yaml`.

`python main.py` only reads the XML files directly in `data/source/`, not the uploads in its subfolders. The upload must be written by this same service (the folder is local to each pod).


### Inbound/outbound historical reference sets

The frontend sends `proposal_type` during upload, and the watcher carries it into the AI mapping settings. The pipeline reads matched examples from `data/historical/inbound/<company>/` for inbound or `data/historical/outbound/<company>/` for outbound. There are no separate order or delivery directories. Existing historical company folders have been moved into `outbound/`.

Place inbound XML pairs into `inbound/<company>/`, using the existing `*_Original.xml` and `*_Converted.xml` naming convention. An inbound upload without valid inbound reference pairs fails with an input-data error instead of silently consuming outbound examples. The earlier flat `historical/<company>/` layout is still recognized for small legacy test datasets only when neither direction folder exists.

For local runs, choose the direction using `python main.py --proposal-type inbound --preview` or `--proposal-type outbound --preview`. Proposal subtypes beginning with `inbound-` or `outbound-` share the corresponding historical dataset.
