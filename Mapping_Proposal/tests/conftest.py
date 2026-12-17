"""Shared pytest fixtures for all tests (e.g. paths to tests/fixtures, a fake Gemini).

Tests must never call the real Gemini API and must not depend on ai_tool/data/,
which is not in Git. Use the small example files in tests/fixtures/ instead.
"""
from __future__ import annotations

import re

import pytest

# Jira (Xray) test case per automated test, written as "test_key" into the JUnit report:
#   pytest --junitxml=test-results/pytest-junit.xml
# and import that file in Jira: Import Execution Results -> JUnit.
# Tests of story IT2627T06-288 are named test_tc_288_<nr>_...
XRAY_KEYS = {
    'IT2627T06-366': ['test_tc_288_01', 'test_tc_288_05', 'test_tc_288_17',    # TC-288-01 one worker per upload
                      'test_tc_288_19'],
    'IT2627T06-367': ['test_tc_288_02', 'test_tc_288_08'],                     # TC-288-02 running upload not restarted
    'IT2627T06-368': ['test_tc_288_03', 'test_tc_288_04', 'test_tc_288_12',    # TC-288-03 take over after a crash
                      'test_tc_288_13', 'test_tc_288_14', 'test_tc_288_15', 'test_tc_288_18',
                      'test_tc_288_20'],
    'IT2627T06-369': ['test_tc_288_06',                                        # TC-288-04 retry and checkpoints
                      'test_temporary_failure_keeps_same_upload_and_can_resume_after_restart',
                      'test_real_pipeline_restores_first_batch_after_transient_second_batch_failure'],
    'IT2627T06-371': ['test_tc_288_07', 'test_tc_288_09', 'test_tc_288_10',    # TC-288-05 no double AI calls
                      'test_tc_288_11', 'test_tc_288_16'],
}
_KEY_BY_TEST = {name: key for key, names in XRAY_KEYS.items() for name in names}
_TC_PREFIX = re.compile(r'^test_tc_\d+_\d+')
# Story IT2627T06-292 tests carry their TC-292-xx id in the docstring
_XRAY_BY_TC = {
    'TC-292-01': 'IT2627T06-378',
    'TC-292-02': 'IT2627T06-379',
    'TC-292-03': 'IT2627T06-380',
    'TC-292-04': 'IT2627T06-381',
    'TC-292-05': 'IT2627T06-382',
    'TC-292-06': 'IT2627T06-383',
}
_TC_DOC = re.compile(r'\b(TC-\d+-\d+)\b')


def _xray_key(test_name: str, doc: str | None = None) -> str | None:
    name = test_name.split('[', 1)[0]
    match = _TC_PREFIX.match(name)
    key = _KEY_BY_TEST.get(match.group(0) if match else name)
    if key:
        return key
    if doc:
        doc_match = _TC_DOC.search(doc)
        if doc_match:
            return _XRAY_BY_TC.get(doc_match.group(1))
    return None


@pytest.fixture(autouse=True)
def _xray_test_key(request, record_property):
    doc = getattr(getattr(request.node, 'obj', None), '__doc__', None)
    key = _xray_key(request.node.name, doc)
    if key:
        record_property('test_key', key)


@pytest.fixture(autouse=True)
def _default_auth_disabled_for_legacy_tests(request, monkeypatch):
    """Allow legacy unit/API tests to run without Keycloak unless testing auth explicitly."""
    if 'test_auth' not in request.node.nodeid:
        monkeypatch.setenv('AUTH_ENABLED', 'false')
