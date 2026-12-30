"""Rank an already bounded, single-source sample. Never treat clicks as plays."""

from collections import Counter
from decimal import Decimal, ROUND_HALF_UP

from .related_matching import normalize


_LIMIT = 10


def _card(item, reason):
    return {**item, "reason_label": reason}


def _score_label(score):
    # Match the clients' one-decimal display, without rounding for selection.
    value = Decimal(str(score)).quantize(Decimal("0.1"), rounding=ROUND_HALF_UP)
    return f"片源标注豆瓣 {value}"


def _heat(items, positions):
    # A single default number repeated across the entire page gives no
    # comparative signal. Keep weekly and cumulative counts on separate scales.
    ranked = []
    for identity, rank in positions.items():
        if identity in items:
            ranked.append((0, rank, items[identity], f"TMDB 周榜第 {rank} 名"))
    selected = set(positions)
    for tier, field, label in ((1, "weekly_clicks", "片源周点击靠前"), (2, "total_clicks", "片源总点击靠前")):
        values = {item[field] for item in items.values() if item.get(field)}
        if len(values) < 2:
            continue
        for identity, item in items.items():
            clicks = item.get(field)
            if clicks and identity not in selected:
                ranked.append((tier, -clicks, item, label))
                selected.add(identity)
    ranked.sort(key=lambda row: row[:2])
    return [_card(item, label) for _, _, item, label in ranked[:_LIMIT]]


def _traits(item):
    for field, weight in (("genres", 3), ("directors", 3), ("actors", 2), ("category", 1)):
        values = [item.get(field, "")] if field == "category" else item.get(field, [])
        seen = set()
        for text in values:
            key = normalize(text)
            if (key in seen or key in {"", "未知", "其他", "其它", "暂无", "无", "不详", "null", "unknown"}
                    or field == "category" and key in {"电影", "电视剧", "剧集", "连续剧"}):
                continue
            seen.add(key)
            yield (field, key), weight, text


def _personalized(items, known, seeds):
    preferences = Counter()
    for identity, kind, weight, saved in seeds:
        # Pre-upgrade items may still have their facets in the current sample.
        current = items.get(identity, {})
        if current.get("kind") == kind:
            saved = {**saved, **{k: v for k, v in current.items() if v}}
        for feature, importance, _ in _traits(saved):
            preferences[feature] += weight * importance
    if not preferences:
        return []
    ranked = []
    for identity, item in items.items():
        if identity in known:
            continue
        matches = [(preferences[key], key[0], name) for key, _, name in _traits(item) if preferences[key]]
        if matches:
            _, field, name = max(matches, key=lambda match: match[0])
            reason = {"genres": "相似题材", "directors": "同导演", "actors": "同演员", "category": "同分类"}[field]
            ranked.append((sum(value for value, _, _ in matches), _card(item, f"{reason} · {name[:16]}")))
    ranked.sort(key=lambda row: -row[0])
    return [card for _, card in ranked[:_LIMIT]]


def select(items, positions, history):
    rated = [(item["douban_score"], item) for item in items.values() if (item.get("douban_score") or 0) >= 7]
    rated.sort(key=lambda row: -row[0])
    return {"trending": _heat(items, positions),
            "top_rated": [_card(item, _score_label(score)) for score, item in rated[:_LIMIT]],
            "personalized": _personalized(items, *history)}
