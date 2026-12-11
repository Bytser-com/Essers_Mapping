"""Common prompt construction for all AI providers (not tied to an SDK)."""
from __future__ import annotations

import json

from .config import PROMPT_PATH


def build_mapping_contents(
    source_fields: list[dict],
    target_fields: list[dict],
    all_target_fields: list[dict],
    source_documents: list[dict],
    historical_pairs: list[dict],
    verified_examples: list[dict] | dict | None = None,
) -> str:
    """Assemble one prompt. Keeps full XML text, never pre-infers a mapping.

    File inventories are sent as compact path *indexes*: these are authoritative
    valid-path lists, not substitutes for the full raw XML examples.
    """
    instructions = PROMPT_PATH.read_text(encoding='utf-8')
    source_index = [
        {
            'path': f['path'], 'kind': f['kind'], 'count': f['count'],
            'files_count': len(f.get('files', [])), 'examples': f.get('examples', []),
            'repeating_ancestors': f.get('repeating_ancestors', []),
        }
        for f in source_fields
    ]
    target_index = [
        {'path': f['path'], 'kind': f.get('kind', 'element'),
         'examples': f.get('examples', []),
         'repeating_ancestors': f.get('repeating_ancestors', [])}
        for f in target_fields
    ]
    context = {
        'source_inventory_all_valid_paths': source_index,
        'common_target_inventory_all_valid_paths': [f['path'] for f in all_target_fields],
        'requested_target_fields_to_map': target_index,
        'verified_reference_examples': verified_examples or [],
    }
    chunks = [instructions, '\n\nSTRUCTURED CONTEXT (JSON indexes; not converted XML):',
              json.dumps(context, ensure_ascii=False, separators=(',', ':'))]
    chunks.append('\n\nNEW CUSTOMER ORIGINAL XML EXAMPLES (raw XML; no target result available):')
    for document in source_documents:
        chunks.extend([
            f"\n--- ORIGINAL CUSTOMER XML FILE: {document['filename']} ---\n",
            document['xml'], '\n--- END ORIGINAL CUSTOMER XML ---',
        ])
    chunks.append('\n\nHISTORICAL MATCHED CONVERSION EXAMPLES (raw XML; paired by ID):')
    for pair in historical_pairs:
        chunks.extend([
            f"\n--- HISTORICAL ORIGINAL: {pair['company']} / {pair['pair_id']} / {pair['original_filename']} ---\n",
            pair['original_xml'],
            '\n--- END HISTORICAL ORIGINAL ---',
            f"\n--- MATCHING HISTORICAL CONVERTED: {pair['company']} / {pair['pair_id']} / {pair['converted_filename']} ---\n",
            pair['converted_xml'],
            '\n--- END HISTORICAL CONVERTED ---',
        ])
    chunks.append(
        '\n\nFINAL REQUEST: Return precisely one proposal per requested target_path. '
        'Use only valid new-customer source paths; historical source paths are not valid. '
        'Do not omit uncertain targets. Generate DIRECT, FIXED or BLANK only. '
        'Put loop context only in the structured loop string, not executable logic. '
        'Produce ONLY the structured JSON response.'
    )
    return '\n'.join(chunks)
