from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timedelta

VISIT_FROM = timedelta(hours=7)  # a shorter stay overnight is part of the travelling


@dataclass(frozen=True)
class Leg:
    """One stage of a trip. `price` is in EUR for the whole party."""

    mode: str  # "bus" | "flight" | "transfer"
    origin: str
    destination: str
    depart: datetime  # always timezone-aware
    arrive: datetime
    price: float
    carrier: str = ""
    number: str = ""
    estimated: bool = False
    changes: int = 0
    url: str = field(default="", compare=False)

    @property
    def duration(self) -> timedelta:
        return self.arrive - self.depart


@dataclass(frozen=True)
class Trip:
    legs: tuple[Leg, ...]
    via: str = ""
    nights: int = 0
    layover: timedelta = field(default=timedelta())  # in the city, without the airport and the way there

    @property
    def price(self) -> float:
        return round(sum(leg.price for leg in self.legs), 2)

    @property
    def depart(self) -> datetime:
        return self.legs[0].depart

    @property
    def arrive(self) -> datetime:
        return self.legs[-1].arrive

    @property
    def elapsed_hours(self) -> float:
        return (self.arrive - self.depart).total_seconds() / 3600

    @property
    def travel_hours(self) -> float:
        """Door-to-door time. A stay overnight that's long enough to sleep is a
        visit, not travel, so the layover is left out for those trips."""
        if self.nights and self.layover >= VISIT_FROM:
            return self.elapsed_hours - self.layover.total_seconds() / 3600
        return self.elapsed_hours

    def score(self, value_per_hour: float) -> float:
        return self.price + value_per_hour * self.travel_hours


def nights_between(start: datetime, end: datetime) -> int:
    """How many nights you'd need a bed for: the number of 03:00s in the gap."""
    end = end.astimezone(start.tzinfo)
    mark = start.replace(hour=3, minute=0, second=0, microsecond=0)
    if mark <= start:
        mark += timedelta(days=1)
    if mark >= end:
        return 0
    return (end - mark).days + 1


def best_by_nights(trips: list[Trip], value_per_hour: float, top: int, everything: bool = False) -> list[Trip]:
    """The trips to show. Trips with a different number of nights are compared
    separately, because lodging isn't in the price."""
    shown = []
    for nights in sorted({t.nights for t in trips}):
        group = [t for t in trips if t.nights == nights]
        group = group if everything else pareto(group)
        shown += sorted(group, key=lambda t: t.score(value_per_hour))[:top]
    return shown


def pareto(trips: list[Trip]) -> list[Trip]:
    """Trips that no other trip beats on both price and travel time."""
    best: list[Trip] = []
    fastest = float("inf")
    for trip in sorted(trips, key=lambda t: (t.price, t.travel_hours, t.depart)):
        if trip.travel_hours < fastest - 1e-9:
            best.append(trip)
            fastest = trip.travel_hours
    return best
