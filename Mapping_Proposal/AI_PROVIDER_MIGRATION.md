# Mapping Proposal — provider abstraction (Gemini + Claude)

This patch contains *only the modified/new Mapping_Proposal files*, in their original
folder layout. Copy `Essers_Mapping/Mapping_Proposal/` from this archive over the
same directory in your existing branch. It does not contain customer data or secrets.

## Design

`pipeline.py` → `ai/service.py` → `ai/factory.py` → `ai/providers/gemini.py` or
`ai/providers/claude.py` → normalized `AIResponse` → `mapping_validator.py`.

`prompt_builder.py` and `mapping_schema.json` are shared. Retry events and usage
are normalized, and the checkpoint signature includes both provider and model.

## Gemini (default, backward compatible)

Existing `GEMINI_API_KEY` and `GEMINI_MODEL` work without changing your `.env`.
To explicitly select it:

```dotenv
AI_PROVIDER=gemini
AI_MODEL=
GEMINI_API_KEY=...
GEMINI_MODEL=<existing-working-gemini-model>
```

## Claude

An Anthropic API key is separate from Claude's consumer chat subscription.
Select an actually available model ID for your account:

```dotenv
AI_PROVIDER=claude
AI_MODEL=<available-anthropic-model-id>
ANTHROPIC_API_KEY=...
ANTHROPIC_MAX_OUTPUT_TOKENS=8192
```

Run `python main.py --preview` to inspect input (no API calls). Then test a small
run, for example `python main.py --provider claude --limit-targets 2 --batch-size 1`.

Claude uses the Messages API and `output_config.format` JSON Schema. The adapter
adds `additionalProperties: false` to objects in an in-memory copy of the schema;
`mapping_schema.json` is unchanged. The mapping validator still checks paths and
business-rule requirements after generation.

## Notes / limitations

- Claude needs an independently provisioned `ANTHROPIC_API_KEY`, and has **not**
  been live-tested because no Anthropic credentials were supplied. Tests mock SDK
  responses; do an integration test once H. Essers provides an authorized key.
- `AI_PROVIDER=claude` does *not* use GitHub Copilot or Microsoft 365 Copilot.
- A new provider still needs an adapter; changing `AI_PROVIDER` to an unimplemented
  name will give a configuration error, by design.
- Provider-specific context/output limits still apply. Use small target batches
  and adjust output limits based on the selected model.
- If Kubernetes overrides AI settings via Deployment environment, update those
  values before switching providers in Kubernetes. Do not commit credentials.
- Existing Gemini checkpoints have a different signature after this refactor.
  They remain on disk but will not be reused, to prevent cross-provider mixing.

## Testing

From `Mapping_Proposal/`:

```bash
python -m pip install -r requirements.txt
python -m pytest tests/unit tests/integration/test_proposal.py -q
```
