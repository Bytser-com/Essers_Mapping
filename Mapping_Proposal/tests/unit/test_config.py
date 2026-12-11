
"""Tests for shared repository-root environment configuration."""

from scripts import config


def test_shared_root_dotenv_supplies_local_key(tmp_path, monkeypatch):
    """Mapping Proposal must load .env from the repository root."""
    repository = tmp_path / "Essers_Mapping"
    service = repository / "Mapping_Proposal"
    service.mkdir(parents=True)

    (repository / ".env").write_text(
        'GEMINI_API_KEY="root-test-key"\n'
        'AI_PROVIDER="gemini"\n',
        encoding="utf-8",
    )

    monkeypatch.setattr(config, "ROOT", service)
    monkeypatch.setattr(config, "_env_loaded", False)

    # Clear the variable while preserving pytest's environment cleanup.
    monkeypatch.setenv("GEMINI_API_KEY", "")
    monkeypatch.delenv("GEMINI_API_KEY")

    assert config.load_settings().gemini_api_key == "root-test-key"


def test_deployed_key_takes_precedence_over_root_dotenv(tmp_path, monkeypatch):
    """Environment variables must override values from .env."""
    repository = tmp_path / "Essers_Mapping"
    service = repository / "Mapping_Proposal"
    service.mkdir(parents=True)

    (repository / ".env").write_text(
        'GEMINI_API_KEY="local-test-key"\n',
        encoding="utf-8",
    )

    monkeypatch.setattr(config, "ROOT", service)
    monkeypatch.setattr(config, "_env_loaded", False)
    monkeypatch.setenv("GEMINI_API_KEY", "deployment-test-key")

    assert config.load_settings().gemini_api_key == "deployment-test-key"


def test_service_local_dotenv_is_ignored(tmp_path, monkeypatch):
    """A service-local .env must not override the shared root configuration."""
    repository = tmp_path / "Essers_Mapping"
    service = repository / "Mapping_Proposal"
    service.mkdir(parents=True)

    (repository / ".env").write_text(
        'GEMINI_API_KEY="correct-root-key"\n',
        encoding="utf-8",
    )

    (service / ".env").write_text(
        'GEMINI_API_KEY="wrong-service-key"\n',
        encoding="utf-8",
    )

    monkeypatch.setattr(config, "ROOT", service)
    monkeypatch.setattr(config, "_env_loaded", False)

    monkeypatch.setenv("GEMINI_API_KEY", "")
    monkeypatch.delenv("GEMINI_API_KEY")

    assert config.load_settings().gemini_api_key == "correct-root-key"


def test_output_dir_uses_env_variable(tmp_path, monkeypatch):
    custom_output = tmp_path / "custom_output"

    monkeypatch.setattr(config, "ROOT", tmp_path)
    monkeypatch.setattr(config, "_env_loaded", False)
    monkeypatch.setenv("OUTPUT_DIR", str(custom_output))

    assert config._resolve_output_dir() == custom_output


def test_output_dir_falls_back_to_root_output_when_missing(tmp_path, monkeypatch):
    monkeypatch.setattr(config, "ROOT", tmp_path)
    monkeypatch.setattr(config, "_env_loaded", False)
    monkeypatch.delenv("OUTPUT_DIR", raising=False)

    assert config._resolve_output_dir() == tmp_path / "output"
