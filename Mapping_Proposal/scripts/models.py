"""Input and output data structures of the mapping pipeline."""
from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path


@dataclass
class MappingSettings:
    """One compact JSON source representation for every CLI or frontend run."""

    history_pairs: int = 1          # matched original/converted pairs per company
    limit_targets: int = 0          # 0 = all discovered target paths
    batch_size: int = 0             # 0 = all selected target paths in one API call
    target_segment: str = ''        # optional developer-only target filter
    model: str = ''                 # optional developer-only AI model override
    provider: str = ''              # optional provider override
    source_dir: Path | None = None  # uploaded customer XML folder
    proposal_type: str = 'inbound'  # historical direction used for this proposal
    # Asked before every AI batch; False when another worker took the upload over (several replicas)
    still_owner: Callable[[], bool] | None = field(default=None, compare=False, repr=False)

    @property
    def history_direction(self) -> str:
        value = self.proposal_type.strip().lower()
        if value == 'inbound' or value.startswith(('inbound-', 'inboud-')) or value == 'inboud':
            return 'inbound'
        if value == 'outbound' or value.startswith('outbound-'):
            return 'outbound'
        raise ValueError(f'Unsupported proposal type: {self.proposal_type!r}')

    def validate(self) -> None:
        _ = self.history_direction
        if self.history_pairs < 0 or self.limit_targets < 0 or self.batch_size < 0:
            raise ValueError('history-pairs, limit-targets and batch-size must be >= 0 (0 = all for targets/batches).')


# Returned by preview_mapping(). Contains only counts and file names, never XML
# content, so it is safe to show in a console or (later) an API response.
@dataclass
class PreviewResult:
    """What a run with these settings would send, without calling Gemini."""

    companies: dict[str, int]
    source_file_count: int
    source_field_count: int
    converted_file_count: int
    target_path_count: int
    selected_target_count: int
    historical_documents: list[str]
    first_request_chars: int
    batch_count: int
    compact_source_chars: int = 0


# Returned by run_mapping(). The Excel file itself stays on disk at workbook_path.
@dataclass
class MappingResult:
    """Outcome of a completed mapping run."""

    run_id: str
    run_dir: Path
    workbook_path: Path
    mapping_rows: int
    placeholders: int
    rejected_proposals: int
    structural_issues: int
    batches_restored: int = 0
    warnings: list[str] = field(default_factory=list)
