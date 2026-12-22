"""Automatic mechanic tag extraction from Moonton skill descriptions + counter-item rules."""

from __future__ import annotations

import re

_HTML_TAG_RE = re.compile(r"<[^>]+>")


def strip_tags(text: str) -> str:
    return _HTML_TAG_RE.sub(" ", text or "")


def infer_damage_type(roles: list[str], skill_text: str) -> str:
    text = skill_text.lower()
    phys_hits = len(re.findall(r"\bphysical damage\b", text))
    magic_hits = len(re.findall(r"\bmagic damage\b", text))
    true_hits = len(re.findall(r"\btrue damage\b", text))

    role_set = {r.lower() for r in roles}
    if true_hits >= 3 and true_hits >= max(phys_hits, magic_hits):
        return "true"
    if phys_hits > 0 and magic_hits > 0:
        ratio = min(phys_hits, magic_hits) / max(phys_hits, magic_hits)
        if ratio >= 0.45:
            return "mixed"
    if magic_hits > phys_hits:
        return "magic"
    if phys_hits > magic_hits:
        return "physical"
    # Role-based fallback
    if "mage" in role_set:
        return "magic"
    if "marksman" in role_set or "assassin" in role_set or "fighter" in role_set:
        return "physical"
    return "magic" if "support" in role_set else "physical"


def extract_mechanic_tags(
    roles: list[str],
    specialities: list[str],
    durability: int,
    offense: int,
    control: int,
    skill_text: str,
) -> tuple[str, ...]:
    text = strip_tags(skill_text).lower()
    role_set = {r.lower() for r in roles}
    spec_set = {s.lower() for s in specialities}
    tags: set[str] = set()

    # Frontline / durability
    if "tank" in role_set or durability >= 70 or "guard" in spec_set:
        tags.add("frontline")
    if "support" in role_set:
        tags.add("support")

    # Crowd control (exclude defensive mentions like "interrupted by Suppression")
    suppress_match = re.search(r"\bsuppress(es|ed|ing)\b", text) and not re.search(
        r"only be interrupted by\s+suppression", text
    )
    if re.search(r"\bsuppress(es|ing)\s+(the\s+)?(target|enemy|enemies|nearby)\b", text) or (
        suppress_match and "interrupted by" not in text
    ):
        tags.add("suppress")
        tags.add("hard_cc")
    if any(k in text for k in ("stun", "airborne", "knock up", "knockback", "immobilize", "taunt", "terrify", "transform", "pull")):
        tags.add("hard_cc")
    elif control >= 60 or "crowd control" in spec_set or "control" in spec_set:
        tags.add("hard_cc")
    if "slow" in text:
        tags.add("slow")

    # Anti-dash / grounding
    if any(
        k in text
        for k in (
            "grounded",
            "cannot use blink",
            "cannot use dash",
            "use mobility skills",
            "interrupts dash",
            "phoveus",
            "blink or charge",
        )
    ):
        tags.add("anti_dash")
    if "suppress" in tags:
        tags.add("anti_dash")

    # Mobility / dive
    if any(k in text for k in ("blink", "dash", "charges forward", "leaps", "teleports")) or "chase" in spec_set or "assassin" in role_set:
        tags.add("mobility")
    if "assassin" in role_set or "chase" in spec_set:
        tags.add("dive")

    # Sustain / healing / shield
    if any(k in text for k in ("restore hp", "restores hp", "recovers hp", "heal", "regen", "lifesteal", "spell vamp")) or "regen" in spec_set:
        tags.add("sustain_heal")
    if "shield" in text:
        tags.add("shield")

    # Damage profile & macro
    if "burst" in spec_set or "finisher" in spec_set or offense >= 80:
        tags.add("burst")
    if "poke" in spec_set or "mage" in role_set:
        tags.add("poke")
    if "dps" in spec_set or "damage" in spec_set or "marksman" in role_set:
        tags.add("dps")
    if "push" in spec_set or "marksman" in role_set:
        tags.add("push")
    if "initiator" in spec_set or ("tank" in role_set and control >= 60):
        tags.add("engage")
    if "charge" in spec_set or "poke" in spec_set or "mage" in role_set or "marksman" in role_set:
        tags.add("wave_clear")
    if "true damage" in text or "max hp" in text:
        tags.add("tank_melter")
    if "immune" in text or "untargetable" in text or "purify" in text or "remove all debuffs" in text:
        tags.add("cc_immune")

    return tuple(sorted(tags))


def infer_power_phase(
    roles: list[str],
    specialities: list[str],
    avg_early_wr: float | None,
    avg_late_wr: float | None,
) -> str:
    if avg_early_wr is not None and avg_late_wr is not None and (avg_early_wr > 0 and avg_late_wr > 0):
        diff = avg_early_wr - avg_late_wr
        if diff >= 0.03:
            return "early"
        if diff <= -0.03:
            return "late"
        return "mid"
    role_set = {r.lower() for r in roles}
    spec_set = {s.lower() for s in specialities}
    if "marksman" in role_set:
        return "late"
    if "assassin" in role_set or "support" in role_set:
        return "early"
    if "burst" in spec_set:
        return "mid"
    return "balanced"
