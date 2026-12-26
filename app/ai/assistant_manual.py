"""Read only the public excerpts packaged with this release, never the user's library."""
from functools import lru_cache
import json
from pathlib import Path
import re

from .assistant_common import contains_private_text
from .client import MAX_INPUT_BYTES


_INDEX = Path(__file__).resolve().parents[2] / "docs" / "settings-assistant-topics.json"
_PUBLIC = ("id", "title", "page", "anchor", "section")


@lru_cache(maxsize=1)
def manual():
    return json.loads(_INDEX.read_text(encoding="utf-8"))


def topic(topic_id):
    return next(t for t in manual() if t["id"] == topic_id)


def references(topics):
    return [{key: t[key] for key in _PUBLIC} for t in topics]


def score(topic, text):
    # ASCII labels such as "ai" should match "AI助手" but not "failed".
    text = text.casefold()

    def matches(word):
        word = word.casefold()
        return word in text and (not word.isascii() or re.search(
            rf"(?<![a-z0-9]){re.escape(word)}(?![a-z0-9])", text))

    return sum(min(len(word), 10) for word in {topic["title"], *topic["keywords"]} if matches(word))


def rank(text):
    scores = [(weight, t) for t in manual() if (weight := score(t, text)) > 0]
    return [t for _, t in sorted(scores, key=lambda item: -item[0])]


def relevant_topics(body, advice):
    hits = rank(body.question)
    if advice:
        hits = [topic(advice.topic_id), *(t for t in hits if t["id"] != advice.topic_id)]
    if not hits and re.search(r"然后|接着|继续|刚才|上面|这个|具体|那|还[是有]|下一步|帮我改|怎么办|试过", body.question):
        for turn in reversed(body.history):
            if contains_private_text(turn.question) or contains_private_text(turn.answer):
                break
            hits = rank(turn.question)
            if hits:
                break
    return hits[:4]


def fit_history(payload, instruction):
    budget = MAX_INPUT_BYTES - len(instruction.encode())
    while payload["history"] and len(json.dumps(payload, ensure_ascii=False).encode()) > budget:
        payload["history"].pop(0)
