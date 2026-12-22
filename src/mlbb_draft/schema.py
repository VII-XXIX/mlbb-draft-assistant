"""Data models and JSON serialization helpers for MLBB draft bundles."""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
from enum import Enum
import json
from pathlib import Path
from typing import Any


class Lane(str, Enum):
    GOLD = "gold"
    MID = "mid"
    EXP = "exp"
    JUNGLE = "jungle"
    ROAM = "roam"


ALL_LANES: tuple[Lane, ...] = (
    Lane.JUNGLE,
    Lane.GOLD,
    Lane.MID,
    Lane.EXP,
    Lane.ROAM,
)


class RankTier(str, Enum):
    ALL = "all"
    EPIC = "epic"
    LEGEND = "legend"
    MYTHIC = "mythic"
    HONOR = "honor"
    GLORY = "glory"


RANK_BIGRANK_MAP: dict[RankTier, str] = {
    RankTier.EPIC: "5",
    RankTier.LEGEND: "6",
    RankTier.MYTHIC: "7",
    RankTier.HONOR: "8",
    RankTier.GLORY: "9",
    RankTier.ALL: "101",
}


class QueueType(str, Enum):
    SOLO = "solo"
    DUO_TRIO = "duo_trio"
    FIVE_MAN = "five_man"


class DraftFormat(str, Enum):
    BAN_6 = "ban_6"
    BAN_10 = "ban_10"


@dataclass(frozen=True)
class HeroStats:
    win_rate: float
    pick_rate: float
    ban_rate: float
    trend_wr_delta: float = 0.0
    trend_br_delta: float = 0.0


@dataclass(frozen=True)
class MatchupEdge:
    hero_id: int
    increase_win_rate: float
    appearance_rate: float = 0.0
    hero_win_rate: float = 0.5
    early_wr: float = 0.5
    mid_wr: float = 0.5
    late_wr: float = 0.5


@dataclass(frozen=True)
class HeroRecord:
    id: int
    name: str
    head_url: str
    square_head_url: str
    roles: tuple[str, ...]
    lanes: tuple[Lane, ...]
    specialities: tuple[str, ...]
    durability: int
    offense: int
    control: int
    difficulty: int
    damage_type: str  # "physical" | "magic" | "mixed" | "true"
    tags: tuple[str, ...]
    power_phase: str  # "early" | "mid" | "late" | "balanced"
    skin_count: int = 1
    patch_status: str = "neutral"  # "buff" | "nerf" | "adjust" | "new" | "neutral"
    stats_by_rank: dict[str, HeroStats] = field(default_factory=dict)
    # Matchup data keyed by rank tier ("epic", "legend", "mythic", "honor", "glory", "all")
    # strong_against: heroes this hero beats (+WR delta for main hero)
    strong_against: dict[str, tuple[MatchupEdge, ...]] = field(default_factory=dict)
    # weak_against: heroes that beat this hero (-WR delta for main hero)
    weak_against: dict[str, tuple[MatchupEdge, ...]] = field(default_factory=dict)
    # synergy_with: allies that pair well (+WR delta)
    synergy_with: dict[str, tuple[MatchupEdge, ...]] = field(default_factory=dict)
    # anti_synergy_with: allies that pair poorly (-WR delta)
    anti_synergy_with: dict[str, tuple[MatchupEdge, ...]] = field(default_factory=dict)
    # Optional curated relation descriptions from Moonton catalog
    assist_desc: str = ""
    strong_desc: str = ""
    weak_desc: str = ""

    def stats_for(self, rank: RankTier) -> HeroStats:
        return (
            self.stats_by_rank.get(rank.value)
            or self.stats_by_rank.get(RankTier.ALL.value)
            or HeroStats(win_rate=0.5, pick_rate=0.0, ban_rate=0.0)
        )


@dataclass
class Bundle:
    schema_version: str
    patch_version: str
    updated_at_iso: str
    source: str
    hero_count: int
    heroes: dict[int, HeroRecord]

    def by_name(self, name: str) -> HeroRecord | None:
        key = name.strip().lower()
        for hero in self.heroes.values():
            if hero.name.lower() == key:
                return hero
        return None

    def to_dict(self) -> dict[str, Any]:
        return {
            "schema_version": self.schema_version,
            "patch_version": self.patch_version,
            "updated_at_iso": self.updated_at_iso,
            "source": self.source,
            "hero_count": len(self.heroes),
            "heroes": [asdict(h) for h in sorted(self.heroes.values(), key=lambda x: x.id)],
        }

    def save(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        payload = self.to_dict()

        def _encode(obj: Any) -> Any:
            if isinstance(obj, Enum):
                return obj.value
            raise TypeError(f"Unsupported type: {type(obj)}")

        path.write_text(json.dumps(payload, default=_encode, indent=2), encoding="utf-8")

    @classmethod
    def load(cls, path: Path) -> "Bundle":
        raw = json.loads(path.read_text(encoding="utf-8"))
        heroes: dict[int, HeroRecord] = {}
        for h in raw["heroes"]:
            stats = {k: HeroStats(**v) for k, v in h.get("stats_by_rank", {}).items()}
            strong = {k: tuple(MatchupEdge(**e) for e in v) for k, v in h.get("strong_against", {}).items()}
            weak = {k: tuple(MatchupEdge(**e) for e in v) for k, v in h.get("weak_against", {}).items()}
            syn = {k: tuple(MatchupEdge(**e) for e in v) for k, v in h.get("synergy_with", {}).items()}
            asyn = {k: tuple(MatchupEdge(**e) for e in v) for k, v in h.get("anti_synergy_with", {}).items()}
            rec = HeroRecord(
                id=int(h["id"]),
                name=h["name"],
                head_url=h.get("head_url", ""),
                square_head_url=h.get("square_head_url", ""),
                roles=tuple(h.get("roles", ())),
                lanes=tuple(Lane(l) for l in h.get("lanes", ())),
                specialities=tuple(h.get("specialities", ())),
                durability=int(h.get("durability", 50)),
                offense=int(h.get("offense", 50)),
                control=int(h.get("control", 50)),
                difficulty=int(h.get("difficulty", 50)),
                damage_type=h.get("damage_type", "physical"),
                tags=tuple(h.get("tags", ())),
                power_phase=h.get("power_phase", "balanced"),
                skin_count=int(h.get("skin_count", 1)),
                patch_status=h.get("patch_status", "neutral"),
                stats_by_rank=stats,
                strong_against=strong,
                weak_against=weak,
                synergy_with=syn,
                anti_synergy_with=asyn,
                assist_desc=h.get("assist_desc", ""),
                strong_desc=h.get("strong_desc", ""),
                weak_desc=h.get("weak_desc", ""),
            )
            heroes[rec.id] = rec
        return cls(
            schema_version=raw["schema_version"],
            patch_version=raw["patch_version"],
            updated_at_iso=raw["updated_at_iso"],
            source=raw["source"],
            hero_count=len(heroes),
            heroes=heroes,
        )


@dataclass
class UserHeroPool:
    """Personal mastery weights (1..5 stars per hero ID) and role preferences."""

    mastery: dict[int, int] = field(default_factory=dict)  # hero_id -> 1..5
    main_lanes: tuple[Lane, ...] = ()
    exclude_unlisted: bool = False


@dataclass
class PickSlot:
    hero_id: int
    lane: Lane | None = None


@dataclass
class DraftState:
    rank_tier: RankTier = RankTier.MYTHIC
    queue_type: QueueType = QueueType.SOLO
    draft_format: DraftFormat = DraftFormat.BAN_10
    side: str = "blue"  # "blue" (first pick) | "red" (second pick)
    ally_bans: tuple[int, ...] = ()
    enemy_bans: tuple[int, ...] = ()
    ally_picks: tuple[PickSlot, ...] = ()
    enemy_picks: tuple[PickSlot, ...] = ()
    ally_hovers: tuple[int, ...] = ()
    enemy_hovers: tuple[int, ...] = ()
    pick_slot_index: int = 1  # 1..5 (1-2 = early/blind, 3 = mid, 4-5 = counter)
    target_lane: Lane | None = None


@dataclass(frozen=True)
class BanRecommendation:
    hero_id: int
    hero_name: str
    head_url: str
    score: float
    ban_type: str  # "safe_meta" | "protect_plan" | "high_threat"
    reasons: tuple[str, ...]
    win_rate: float
    ban_rate: float
    warning: str = ""


@dataclass(frozen=True)
class PickRecommendation:
    hero_id: int
    hero_name: str
    head_url: str
    lane: Lane
    score: float
    breakdown: dict[str, float]
    reasons: tuple[str, ...]
    win_rate: float
    ban_rate: float
    in_pool: bool


@dataclass(frozen=True)
class CompAnalysis:
    physical_count: int
    magic_count: int
    true_mixed_count: int
    frontline_score: float
    cc_score: float
    wave_clear_score: float
    mobility_score: float
    sustain_score: float
    burst_score: float
    early_power: float
    late_power: float
    filled_lanes: tuple[Lane, ...]
    open_lanes: tuple[Lane, ...]
    warnings: tuple[str, ...]


@dataclass(frozen=True)
class CounterItemTip:
    item_name: str
    reason: str
    target_heroes: tuple[str, ...]


@dataclass(frozen=True)
class PostLockTips:
    battle_spells: tuple[str, ...]
    counter_items: tuple[CounterItemTip, ...]
    emblem_tip: str
    win_condition: str


@dataclass(frozen=True)
class DraftReport:
    phase: str  # "ban" | "pick" | "adjust"
    patch_version: str
    rank_tier: RankTier
    bans: tuple[BanRecommendation, ...]
    picks_by_lane: dict[str, tuple[PickRecommendation, ...]]
    top_overall: tuple[PickRecommendation, ...]
    ally_comp: CompAnalysis
    enemy_comp: CompAnalysis
    post_lock_tips: PostLockTips | None = None
