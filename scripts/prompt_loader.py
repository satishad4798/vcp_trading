"""Load editable Markdown prompt templates from prompts/<name>.md with {{var}} substitution."""
from __future__ import annotations

from pathlib import Path


def _prompts_dir() -> Path:
    here = Path(__file__).resolve().parent
    # Android Chaquopy bundles prompts/ inside python/prompts/; Mac repo keeps it at <root>/prompts/
    local = here / "prompts"
    if local.is_dir():
        return local
    repo_root = here.parent / "prompts"
    if repo_root.is_dir():
        return repo_root
    raise FileNotFoundError(f"prompts directory not found near {here}")


def load_prompt(name: str, **variables: object) -> str:
    """Read prompts/<name>.md and substitute {{key}} placeholders without touching JSON braces."""
    path = _prompts_dir() / f"{name}.md"
    text = path.read_text(encoding="utf-8")
    for key, val in variables.items():
        text = text.replace(f"{{{{{key}}}}}", str(val))
    return text
