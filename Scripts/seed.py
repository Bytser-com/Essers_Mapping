#!/usr/bin/env python3
"""Central seeding script for local development, testing, and CI/CD.

Seeds sample proposals and mapping packages into the configured storage
(SFTP server when configured in .env, or local data/sftp-shared/ otherwise).

Usage from repository root:
    python Scripts/seed.py                 # Seeds both proposals and packages
    python Scripts/seed.py --force         # Overwrite existing files
    python Scripts/seed.py --local         # Force local storage instead of SFTP
    python Scripts/seed.py --proposals     # Seed only proposals
    python Scripts/seed.py --packages      # Seed only mapping packages
    python Scripts/seed.py --client <name> # Filter by client
"""
from __future__ import annotations

import argparse
import json
import logging
import os
import posixpath
import sys
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent

logging.basicConfig(level=logging.INFO, format='%(levelname)s: %(message)s')
logger = logging.getLogger(__name__)

# ---------------------------------------------------------------------------
# Sample Proposals Configuration
# ---------------------------------------------------------------------------
# (folder, customer, version, uploaded_at, status, ai_status, proposal_type)
PROPOSAL_EXAMPLES = [
    ('voorbeeldbedrijf-a', 'Voorbeeldbedrijf A', 1, '2026-10-22T14:05:00+02:00', 'AI_GENERATING', 'RUNNING', 'inbound'),
    ('voorbeeldbedrijf-b', 'Voorbeeldbedrijf B', 2, '2026-10-21T10:30:00+02:00', 'READY_FOR_REVIEW', None, 'outbound'),
    ('voorbeeldbedrijf-c', 'Voorbeeldbedrijf C', 1, '2026-10-20T16:45:00+02:00', 'AI_CHECKING_REVIEW', 'RUNNING', 'inboud-accept'),
    ('voorbeeldbedrijf-d', 'Voorbeeldbedrijf D', 3, '2026-10-19T09:15:00+02:00', 'RETURNED', 'FAILED', 'inbound'),
    ('voorbeeldbedrijf-e', 'Voorbeeldbedrijf E', 1, '2026-10-18T11:00:00+02:00', 'READY_FOR_REVIEW', None, 'outbound'),
    ('voorbeeldbedrijf-f', 'Voorbeeldbedrijf F', 2, '2026-10-17T13:20:00+02:00', 'IN_REVIEW', None, 'inbound'),
    ('voorbeeldbedrijf-g', 'Voorbeeldbedrijf G (Foutief)', 1, '2026-10-16T15:00:00+02:00', 'IN_REVIEW', None, 'inbound'),
]

def _resolve_template_path(name: str) -> Path:
    """Resolve a template workbook path across local dev, CI, and Kubernetes pod execution."""
    candidates = [
        ROOT / "Mapping_Proposal" / "templates" / name,
        Path("/app/templates") / name,
        ROOT / "templates" / name,
        Path.cwd() / "templates" / name,
        Path.cwd() / "Mapping_Proposal" / "templates" / name,
    ]
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    return candidates[0]


TEMPLATE_PATH = _resolve_template_path("mapping_template.xlsx")
FAULTY_TEMPLATE_PATH = _resolve_template_path("faulty_mapping_template.xlsx")


def _get_proposal_workbook_bytes(folder: str) -> bytes:
    """Return workbook bytes for a proposal. Uses faulty workbook for voorbeeldbedrijf-g."""
    faulty = _resolve_template_path("faulty_mapping_template.xlsx")
    normal = _resolve_template_path("mapping_template.xlsx")
    if folder == "voorbeeldbedrijf-g" and faulty.is_file():
        return faulty.read_bytes()
    if normal.is_file():
        return normal.read_bytes()
    return TEMPLATE_PATH.read_bytes()


def _build_proposal_metadata(
    customer: str,
    version: int,
    uploaded_at: str,
    status: str,
    ai_status: str | None,
    prop_type: str,
    excel_name: str | None,
) -> dict[str, Any]:
    """Build metadata dictionary for an example proposal."""
    metadata: dict[str, Any] = {
        'customer': customer,
        'company': customer,
        'version': f'v{version}',
        'proposal_type': prop_type,
        'proposalType': prop_type,
        'uploaded_at': uploaded_at,
        'createdDate': uploaded_at,
        'status': status,
        'ai_status': ai_status,
        'uploadUser': 'exampleUser',
        'upload_user': 'exampleUser',
        'createdBy': 'exampleUser',
    }

    if excel_name:
        metadata['filename'] = excel_name

    if status == 'RETURNED':
        metadata['ai_review'] = {
            'decision': 'REJECTED',
            'summary': 'Het voorstel bevat tegenstrijdige mappings en ongeldige regels voor meerdere doelvelden.',
            # Same shape as the Mapping Converter stores it: sentences in findings (older frontends),
            # field, problem and solution per finding in issues
            'findings': [
                "/Order/DeliveryDate: Rij 2 en 3 mappen '/Shipment/EstDate' en '/Shipment/ActualDate' zonder conditie op hetzelfde doelveld. Oplossing: Verwijder een van beide rijen of voeg een conditie toe die bepaalt welk bronpad geldt.",
                '/Order/Lines/Quantity: Rij 4 heeft regel DIRECT, maar het bronpad ontbreekt. Oplossing: Vul in rij 4 het bronpad in, of zet de regel op NOT_MAPPED als het veld niet gemapt wordt.',
                '/Order/TotalAmount: Rij 7 heeft regel FIXED, maar er is geen vaste waarde ingevuld. Oplossing: Vul in rij 7 de vaste waarde in, of kies een andere regel.',
            ],
            'issues': [
                {
                    'field': '/Order/DeliveryDate',
                    'problem': "Rij 2 en 3 mappen '/Shipment/EstDate' en '/Shipment/ActualDate' zonder conditie op hetzelfde doelveld.",
                    'solution': 'Verwijder een van beide rijen of voeg een conditie toe die bepaalt welk bronpad geldt.',
                },
                {
                    'field': '/Order/Lines/Quantity',
                    'problem': 'Rij 4 heeft regel DIRECT, maar het bronpad ontbreekt.',
                    'solution': 'Vul in rij 4 het bronpad in, of zet de regel op NOT_MAPPED als het veld niet gemapt wordt.',
                },
                {
                    'field': '/Order/TotalAmount',
                    'problem': 'Rij 7 heeft regel FIXED, maar er is geen vaste waarde ingevuld.',
                    'solution': 'Vul in rij 7 de vaste waarde in, of kies een andere regel.',
                },
            ],
            'finding_count': 3,
            'checked_mappings': 7,
        }

    return metadata


# ---------------------------------------------------------------------------
# Sample Mapping Packages Configuration
# ---------------------------------------------------------------------------
PACKAGE_EXAMPLES: list[dict[str, Any]] = [
    # Nouryon - Inbound (4 versions, v3 active)
    {
        "company": "nouryon",
        "version": "v1",
        "package_type": "inbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "nouryon",
                "package_version": "1.0.0",
                "package_type": "inbound",
                "date_created": "2024-06-19T12:00:00Z",
                "user_created": "analist_a",
                "description": "Mapping for inbound IDOC conversion from DELVRY03 to SHP_OBDLV_SAVE_REPLICA05"
            },
            "mappings": [
                {"source_path": "/DELVRY03/IDOC/@BEGIN", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/@BEGIN"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/@SEGMENT"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/@SEGMENT"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/PARTNER_ID", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/ADDR_NO"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/CITY"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/COUNTRY1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/COUNTRY"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/E1ADRE1/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/@SEGMENT"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/COUNTRY1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/COUNTRYISO"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/E_MAIL", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/E_MAIL"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/LANGUAGE", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/LANGU_ISO"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/HOUSE_SUPL", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/HOUSE_NO"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/NAME1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/NAME"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/NAME2", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/NAME_2"},
                {"source_path": None, "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/NAME_3"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/POSTL_COD1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/POSTL_COD1"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/STREET1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/STREET"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/POSTL_PBOX", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/STR_SUPPL1"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/NAME1", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/STR_SUPPL2"},
                {"source_path": None, "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/TEL1_NUMBER"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/@SEGMENT"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/NTANF", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/TIMESTAMP_UTC"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/QUALF", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/TIMETYPE"}
            ]
        }
    },
    {
        "company": "nouryon",
        "version": "v2",
        "package_type": "inbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "nouryon",
                "package_version": "2.0.0",
                "package_type": "inbound",
                "date_created": "2024-08-10T14:15:00Z",
                "user_created": "analist_b",
                "description": "Added partner email and language mappings for Nouryon inbound delivery"
            },
            "mappings": [
                {"source_path": "/DELVRY03/IDOC/@BEGIN", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/@BEGIN"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/@SEGMENT"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/PARTNER_ID", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/ADDR_NO"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/E_MAIL", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/E_MAIL"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1ADRM1/LANGUAGE", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/E1BPADR11/LANGU_ISO"}
            ]
        }
    },
    {
        "company": "nouryon",
        "version": "v3",
        "package_type": "inbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "nouryon",
                "package_version": "3.0.0",
                "package_type": "inbound",
                "date_created": "2024-09-25T11:00:00Z",
                "user_created": "lead_analyst",
                "description": "Optimized delivery deadline segment mapping (production active)"
            },
            "mappings": [
                {"source_path": "/DELVRY03/IDOC/@BEGIN", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/@BEGIN"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/@SEGMENT"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/NTANF", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/TIMESTAMP_UTC"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/E1EDT13/QUALF", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVDEADLN/TIMETYPE"}
            ]
        }
    },
    {
        "company": "nouryon",
        "version": "v4",
        "package_type": "inbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "nouryon",
                "package_version": "4.0.0-draft",
                "package_type": "inbound",
                "date_created": "2024-11-15T16:45:00Z",
                "user_created": "analist_c",
                "description": "Draft extension with carrier tracking status codes (experimental)"
            },
            "mappings": [
                {"source_path": "/DELVRY03/IDOC/@BEGIN", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/@BEGIN"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/@SEGMENT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/@SEGMENT"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/TRACK_ID", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/TRACKING_NO"}
            ]
        }
    },
    # Nouryon - Outbound
    {
        "company": "nouryon",
        "version": "v1",
        "package_type": "outbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "nouryon",
                "package_version": "1.0.0",
                "package_type": "outbound",
                "date_created": "2024-10-01T10:00:00Z",
                "user_created": "analist_a",
                "description": "Nouryon outbound delivery dispatch notification"
            },
            "mappings": [
                {"source_path": "/DELVRY03/IDOC/E1EDL20/VBELN", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/DELIVERY_NUMBER"},
                {"source_path": "/DELVRY03/IDOC/E1EDL20/LFDAT", "target_path": "/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/DELIVERY_DATE"}
            ]
        }
    },
    # Brunos - Outbound
    {
        "company": "brunos",
        "version": "v1",
        "package_type": "outbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "brunos",
                "package_version": "1.0.0",
                "package_type": "outbound",
                "date_created": "2024-07-01T09:30:00Z",
                "user_created": "analist_b",
                "description": "Mapping package for Brunos outbound shipment notifications"
            },
            "mappings": [
                {"source_path": "/ORDER/HEADER/ID", "target_path": "/SHIPMENT/HEADER/ORDER_ID"},
                {"source_path": "/ORDER/CUSTOMER/NAME", "target_path": "/SHIPMENT/RECIPIENT/NAME"},
                {"source_path": "/ORDER/CUSTOMER/ADDRESS", "target_path": "/SHIPMENT/RECIPIENT/ADDRESS"},
                {"source_path": "/ORDER/CUSTOMER/CITY", "target_path": "/SHIPMENT/RECIPIENT/CITY"},
                {"source_path": "/ORDER/LINES/LINE/ITEM_ID", "target_path": "/SHIPMENT/ITEMS/ITEM/PRODUCT_ID"},
                {"source_path": "/ORDER/LINES/LINE/QTY", "target_path": "/SHIPMENT/ITEMS/ITEM/QUANTITY"}
            ]
        }
    },
    # Brunos - Inbound
    {
        "company": "brunos",
        "version": "v1",
        "package_type": "inbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "brunos",
                "package_version": "1.0.0",
                "package_type": "inbound",
                "date_created": "2024-07-15T11:00:00Z",
                "user_created": "analist_b",
                "description": "Brunos inbound purchase order receipt"
            },
            "mappings": [
                {"source_path": "/PO/HEADER/PO_NUMBER", "target_path": "/ORDER/HEADER/ID"},
                {"source_path": "/PO/SUPPLIER/NAME", "target_path": "/ORDER/VENDOR/NAME"}
            ]
        }
    },
    # Brevalis - Inbound & Outbound
    {
        "company": "brevalis",
        "version": "v1",
        "package_type": "inbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "brevalis",
                "package_version": "1.0.0",
                "package_type": "inbound",
                "date_created": "2024-08-20T13:00:00Z",
                "user_created": "analist_a",
                "description": "Brevalis inbound EDIFACT DESADV conversion"
            },
            "mappings": [
                {"source_path": "/DESADV/BGM/1004", "target_path": "/DELIVERY/HEADER/DOCUMENT_NUMBER"},
                {"source_path": "/DESADV/DTM/2038", "target_path": "/DELIVERY/HEADER/DESPATCH_DATE"}
            ]
        }
    },
    {
        "company": "brevalis",
        "version": "v2",
        "package_type": "outbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "brevalis",
                "package_version": "2.0.0",
                "package_type": "outbound",
                "date_created": "2024-10-12T16:00:00Z",
                "user_created": "analist_c",
                "description": "Brevalis outbound dispatch advice notification"
            },
            "mappings": [
                {"source_path": "/DELIVERY/HEADER/DOCUMENT_NUMBER", "target_path": "/DESADV/BGM/1004"},
                {"source_path": "/DELIVERY/HEADER/DESPATCH_DATE", "target_path": "/DESADV/DTM/2038"}
            ]
        }
    },
    # ArcelorMittal - Inbound
    {
        "company": "arcelormittal",
        "version": "v1",
        "package_type": "inbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "arcelormittal",
                "package_version": "1.0.0",
                "package_type": "inbound",
                "date_created": "2024-09-05T08:45:00Z",
                "user_created": "analist_d",
                "description": "ArcelorMittal steel coil delivery mapping"
            },
            "mappings": [
                {"source_path": "/COIL/HEADER/COIL_ID", "target_path": "/INVENTORY/ITEMS/BATCH_NO"},
                {"source_path": "/COIL/SPECS/WEIGHT", "target_path": "/INVENTORY/ITEMS/NET_WEIGHT"}
            ]
        }
    },
    # Katoen Natie - Outbound
    {
        "company": "katoennatie",
        "version": "v1",
        "package_type": "outbound",
        "package": {
            "schema_version": "1.0",
            "meta": {
                "client_name": "katoennatie",
                "package_version": "1.0.0",
                "package_type": "outbound",
                "date_created": "2024-10-22T15:20:00Z",
                "user_created": "analist_e",
                "description": "Katoen Natie warehouse shipment interface"
            },
            "mappings": [
                {"source_path": "/WAREHOUSE/SHIPMENT/CONSIGNMENT_ID", "target_path": "/TRANSPORT/SHIPMENT/NUMBER"},
                {"source_path": "/WAREHOUSE/SHIPMENT/PALLETS", "target_path": "/TRANSPORT/SHIPMENT/PACKAGE_COUNT"}
            ]
        }
    }
]

# Dedicated active packages configuration per company
ACTIVE_PACKAGE_EXAMPLES: dict[str, dict[str, dict[str, str]]] = {
    "nouryon": {
        "inbound": {
            "version": "v3",
            "updated_at": "2024-10-15T14:30:00Z",
            "updated_by": "lead_analyst",
        },
        "outbound": {
            "version": "v1",
            "updated_at": "2024-10-01T10:00:00Z",
            "updated_by": "analist_a",
        },
    },
    "brunos": {
        "outbound": {
            "version": "v1",
            "updated_at": "2024-07-01T09:30:00Z",
            "updated_by": "analist_b",
        },
        "inbound": {
            "version": "v1",
            "updated_at": "2024-07-15T11:00:00Z",
            "updated_by": "analist_b",
        },
    },
    "brevalis": {
        "inbound": {
            "version": "v1",
            "updated_at": "2024-08-20T13:00:00Z",
            "updated_by": "analist_a",
        },
        "outbound": {
            "version": "v2",
            "updated_at": "2024-10-12T16:00:00Z",
            "updated_by": "analist_c",
        },
    },
    "arcelormittal": {
        "inbound": {
            "version": "v1",
            "updated_at": "2024-09-05T08:45:00Z",
            "updated_by": "analist_d",
        },
    },
    "katoennatie": {
        "outbound": {
            "version": "v1",
            "updated_at": "2024-10-22T15:20:00Z",
            "updated_by": "analist_e",
        },
    },
}


# ---------------------------------------------------------------------------
# Environment Loader
# ---------------------------------------------------------------------------
def load_env() -> None:
    """Load environment variables from repository root .env."""
    candidates = [
        ROOT / '.env',
        ROOT / 'Mapping_Proposal' / '.env',
    ]
    for env_path in candidates:
        if env_path.is_file():
            try:
                for line in env_path.read_text(encoding='utf-8').splitlines():
                    line = line.strip()
                    if not line or line.startswith('#'):
                        continue
                    if line.startswith('export '):
                        line = line[len('export '):].strip()
                    if '=' in line:
                        k, v = line.split('=', 1)
                        k = k.strip()
                        v = v.strip().strip('\'"')
                        if k and k not in os.environ:
                            os.environ[k] = v
                break
            except Exception:
                pass


# ---------------------------------------------------------------------------
# Local Storage Seeder
# ---------------------------------------------------------------------------
def seed_local(
    target_proposals: Path | None,
    target_packages: Path | None,
    force: bool = False,
    client: str | None = None,
) -> tuple[list[str], list[str]]:
    """Seed proposals and/or packages into local directories."""
    created_props: list[str] = []
    created_pkgs: list[str] = []

    # 1. Seed proposals
    if target_proposals is not None:
        target_proposals.mkdir(parents=True, exist_ok=True)
        for folder, customer, version, uploaded_at, status, ai_status, prop_type in PROPOSAL_EXAMPLES:
            if client and customer.lower() != client.lower() and folder.lower() != client.lower():
                continue

            version_dir = target_proposals / folder / f'v{version}' / prop_type
            version_dir.mkdir(parents=True, exist_ok=True)
            meta_path = version_dir / 'proposal.json'

            excel_name = f"{customer.replace(' ', '_')}_v{version}_mapping.xlsx" if status != 'AI_GENERATING' else None

            if force or not meta_path.is_file():
                metadata = _build_proposal_metadata(customer, version, uploaded_at, status, ai_status, prop_type, excel_name)
                meta_path.write_text(json.dumps(metadata, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
                logger.info("Created local proposal metadata: %s", meta_path)
                created_props.append(str(meta_path))
            else:
                logger.info("Local proposal exists, skipped: %s", meta_path)

            if excel_name and _resolve_template_path("mapping_template.xlsx").is_file():
                dest_excel = version_dir / excel_name
                if force or not dest_excel.is_file():
                    dest_excel.write_bytes(_get_proposal_workbook_bytes(folder))
                    logger.info("Created local proposal workbook: %s", dest_excel)

    # 2. Seed mapping packages
    if target_packages is not None:
        target_packages.mkdir(parents=True, exist_ok=True)
        for item in PACKAGE_EXAMPLES:
            company = item["company"]
            version = item["version"]
            prop_type = item["package_type"]

            if client and company.lower() != client.lower():
                continue

            pkg_dir = target_packages / company / version / prop_type
            pkg_dir.mkdir(parents=True, exist_ok=True)
            pkg_file = pkg_dir / "MPackage.json"

            if force or not pkg_file.is_file():
                content = json.dumps(item["package"], indent=2, ensure_ascii=False) + "\n"
                pkg_file.write_text(content, encoding="utf-8")
                logger.info("Created local mapping package: %s", pkg_file)
                created_pkgs.append(str(pkg_file))
            else:
                logger.info("Local mapping package exists, skipped: %s", pkg_file)

        # Seed active packages config (active.json per company)
        for company, active_data in ACTIVE_PACKAGE_EXAMPLES.items():
            if client and company.lower() != client.lower():
                continue
            active_file = target_packages / company / "active.json"
            if force or not active_file.is_file():
                content = json.dumps(active_data, indent=2, ensure_ascii=False) + "\n"
                active_file.parent.mkdir(parents=True, exist_ok=True)
                active_file.write_text(content, encoding="utf-8")
                logger.info("Created local active packages config: %s", active_file)
                created_pkgs.append(str(active_file))
            else:
                logger.info("Local active packages config exists, skipped: %s", active_file)

    return created_props, created_pkgs


# ---------------------------------------------------------------------------
# SFTP Storage Seeder
# ---------------------------------------------------------------------------
def seed_sftp(
    seed_proposals_flag: bool = True,
    seed_packages_flag: bool = True,
    force: bool = False,
    client: str | None = None,
) -> tuple[list[str], list[str]]:
    """Seed proposals and/or mapping packages directly onto the SFTP server."""
    import paramiko

    host = os.getenv("SFTP_SHARED_HOST", "localhost")
    port = int(os.getenv("SFTP_SHARED_PORT", "2222"))
    user = os.getenv("SFTP_SHARED_USER", "shareduser")
    password = os.getenv("SFTP_SHARED_PASSWORD", "devpassword")
    props_base = os.getenv("SFTP_SHARED_PROPOSALS_DIR", "/Proposals").strip() or "/Proposals"
    pkgs_base = os.getenv("SFTP_SHARED_PACKAGES_DIR", "/Packages").strip() or "/Packages"

    logger.info("Connecting to SFTP server %s:%d as %s", host, port, user)

    transport = paramiko.Transport((host, port))
    transport.connect(username=user, password=password)
    sftp = paramiko.SFTPClient.from_transport(transport)
    created_props: list[str] = []
    created_pkgs: list[str] = []

    def make_remote_dirs(path: str) -> None:
        parts = [p for p in path.split('/') if p]
        curr = '/' if path.startswith('/') else ''
        for part in parts:
            curr = posixpath.join(curr, part) if curr != '/' else f'/{part}'
            try:
                sftp.stat(curr)
            except OSError:
                try:
                    sftp.mkdir(curr)
                except OSError:
                    pass

    try:
        # 1. Seed proposals
        if seed_proposals_flag:
            make_remote_dirs(props_base)
            for folder, customer, version, uploaded_at, status, ai_status, prop_type in PROPOSAL_EXAMPLES:
                if client and customer.lower() != client.lower() and folder.lower() != client.lower():
                    continue

                version_dir = posixpath.join(props_base, folder, f'v{version}', prop_type)
                make_remote_dirs(version_dir)
                meta_file = posixpath.join(version_dir, 'proposal.json')

                excel_name = f"{customer.replace(' ', '_')}_v{version}_mapping.xlsx" if status != 'AI_GENERATING' else None

                exists = False
                try:
                    sftp.stat(meta_file)
                    exists = True
                except OSError:
                    pass

                if force or not exists:
                    metadata = _build_proposal_metadata(customer, version, uploaded_at, status, ai_status, prop_type, excel_name)
                    content = json.dumps(metadata, indent=2, ensure_ascii=False) + '\n'
                    temp_meta = posixpath.join(version_dir, '.proposal.json.tmp')
                    with sftp.open(temp_meta, 'wb') as f:
                        f.write(content.encode('utf-8'))
                    try:
                        sftp.posix_rename(temp_meta, meta_file)
                    except OSError:
                        try:
                            sftp.remove(meta_file)
                        except OSError:
                            pass
                        sftp.rename(temp_meta, meta_file)
                    logger.info("Created SFTP proposal metadata: %s", meta_file)
                    created_props.append(meta_file)
                else:
                    logger.info("SFTP proposal exists, skipped: %s", meta_file)

                if excel_name and _resolve_template_path("mapping_template.xlsx").is_file():
                    excel_file = posixpath.join(version_dir, excel_name)
                    excel_exists = False
                    try:
                        sftp.stat(excel_file)
                        excel_exists = True
                    except OSError:
                        pass
                    if force or not excel_exists:
                        content_bytes = _get_proposal_workbook_bytes(folder)
                        with sftp.open(excel_file, "wb") as f:
                            f.write(content_bytes)
                        logger.info("Created SFTP proposal workbook: %s", excel_file)

        # 2. Seed packages
        if seed_packages_flag:
            make_remote_dirs(pkgs_base)
            for item in PACKAGE_EXAMPLES:
                company = item["company"]
                version = item["version"]
                prop_type = item["package_type"]

                if client and company.lower() != client.lower():
                    continue

                folder = posixpath.join(pkgs_base, company, version, prop_type)
                make_remote_dirs(folder)
                remote_file = posixpath.join(folder, "MPackage.json")

                exists = False
                try:
                    sftp.stat(remote_file)
                    exists = True
                except OSError:
                    pass

                if force or not exists:
                    content = json.dumps(item["package"], indent=2, ensure_ascii=False) + "\n"
                    temp_file = posixpath.join(folder, ".MPackage.json.tmp")
                    with sftp.open(temp_file, "wb") as f:
                        f.write(content.encode("utf-8"))
                    try:
                        sftp.posix_rename(temp_file, remote_file)
                    except OSError:
                        try:
                            sftp.remove(remote_file)
                        except OSError:
                            pass
                        sftp.rename(temp_file, remote_file)
                    logger.info("Created SFTP mapping package: %s", remote_file)
                    created_pkgs.append(remote_file)
                else:
                    logger.info("SFTP mapping package exists, skipped: %s", remote_file)

            # Seed active packages config (active.json per company)
            for company, active_data in ACTIVE_PACKAGE_EXAMPLES.items():
                if client and company.lower() != client.lower():
                    continue
                company_folder = posixpath.join(pkgs_base, company)
                make_remote_dirs(company_folder)
                remote_active = posixpath.join(company_folder, "active.json")
                exists = False
                try:
                    sftp.stat(remote_active)
                    exists = True
                except OSError:
                    pass

                if force or not exists:
                    content = json.dumps(active_data, indent=2, ensure_ascii=False) + "\n"
                    temp_file = posixpath.join(company_folder, ".active.json.tmp")
                    with sftp.open(temp_file, "wb") as f:
                        f.write(content.encode("utf-8"))
                    try:
                        sftp.posix_rename(temp_file, remote_active)
                    except OSError:
                        try:
                            sftp.remove(remote_active)
                        except OSError:
                            pass
                        sftp.rename(temp_file, remote_active)
                    logger.info("Created SFTP active packages config: %s", remote_active)
                    created_pkgs.append(remote_active)
                else:
                    logger.info("SFTP active packages config exists, skipped: %s", remote_active)

    finally:
        sftp.close()
        transport.close()

    return created_props, created_pkgs


# ---------------------------------------------------------------------------
# Central Entry Point
# ---------------------------------------------------------------------------
def seed_all(
    force: bool = False,
    local: bool = False,
    proposals: bool = True,
    packages: bool = True,
    client: str | None = None,
) -> tuple[list[str], list[str]]:
    """Seed proposals and/or mapping packages based on environment and options."""
    load_env()
    sftp_host = os.getenv("SFTP_SHARED_HOST")

    if not local and sftp_host:
        try:
            return seed_sftp(
                seed_proposals_flag=proposals,
                seed_packages_flag=packages,
                force=force,
                client=client,
            )
        except Exception as e:
            logger.warning("SFTP seeding failed (%s), falling back to local storage", e)

    local_base = ROOT / "Mapping_Proposal" / "data" / "sftp-shared"
    target_props = (local_base / "proposals") if proposals else None
    target_pkgs = (local_base / "packages") if packages else None

    return seed_local(
        target_proposals=target_props,
        target_packages=target_pkgs,
        force=force,
        client=client,
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Central seeder for proposals and mapping packages.")
    parser.add_argument("--force", "-f", action="store_true", help="Overwrite existing files in storage")
    parser.add_argument("--local", action="store_true", help="Force local filesystem storage instead of SFTP")
    parser.add_argument("--proposals", action="store_true", help="Seed only proposals")
    parser.add_argument("--packages", action="store_true", help="Seed only mapping packages")
    parser.add_argument("--client", "-c", type=str, default=None, help="Filter by client name")
    args = parser.parse_args()

    # If neither flag is passed, seed both by default
    do_proposals = args.proposals or not args.packages
    do_packages = args.packages or not args.proposals

    try:
        props, pkgs = seed_all(
            force=args.force,
            local=args.local,
            proposals=do_proposals,
            packages=do_packages,
            client=args.client,
        )
        print(f"Seeding completed: {len(props)} proposal file(s), {len(pkgs)} package(s) written.")
        return 0
    except Exception as e:
        logger.error("Seeding failed: %s", e)
        return 1


if __name__ == "__main__":
    sys.exit(main())
