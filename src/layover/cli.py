from __future__ import annotations

import argparse
import json
import os
import sys
from datetime import date, time
from pathlib import Path

from .http import Cache, Http, SourceError, default_cache_path
from .models import VISIT_FROM, Leg, Trip, best_by_nights
from .search import Query, Result, Search
from .sources.flixbus import FlixBus
from .sources.ignav import Ignav
from .sources.kiwi import Kiwi
from .sources.ryanair import Ryanair

FREE_REQUESTS = 1000


def main(argv: list[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    cache = Cache(default_cache_path())
    ignav = None
    if args.ignav:
        if not (key := _api_key()):
            print("--ignav needs IGNAV_API_KEY in .env.", file=sys.stderr)
            return 2
        ignav = Ignav(key, cache, args.max_requests)
    http = Http(cache)
    search = Search(FlixBus(http), Kiwi(http), Ryanair(http), ignav, lambda m: print(f"  {m}…", file=sys.stderr))

    low, high = args.nights
    query = Query(
        args.origin, args.destination, args.start, args.end or args.start, args.adults,
        args.max_ride, low, high, args.weekend, args.friday_from, args.airport_minutes,
        args.delay_minutes, args.hour_value, args.details)
    if query.end < query.start:
        print("The end date is before the start date.", file=sys.stderr)
        return 2
    if query.start < date.today():
        print("The start date is in the past.", file=sys.stderr)
        return 2
    try:
        result = search.run(query)
    except SourceError as e:
        print(f"Search failed: {e}", file=sys.stderr)
        return 1

    shown = best_by_nights(result.trips, query.value_per_hour, args.top, args.all)
    if args.json:
        print(json.dumps(_as_json(result, shown), indent=2, ensure_ascii=False))
    else:
        _print(result, shown, query, args.all)
        if ignav:
            print(f"\nIgnav requests: {ignav.used} now, {ignav.used_in_total} in total "
                  f"(the first {FREE_REQUESTS} are free, one time only)")
    return 0


def _api_key() -> str:
    if key := os.environ.get("IGNAV_API_KEY"):
        return key.strip()
    for folder in (Path.cwd(), Path(__file__).resolve().parents[2]):
        env = folder / ".env"
        if env.is_file():
            for line in env.read_text().splitlines():
                name, _, value = line.partition("=")
                if name.strip() == "IGNAV_API_KEY" and value.strip():
                    return value.strip().strip("'\"")
    return ""


def _nights(text: str) -> tuple[int, int]:
    low, _, high = text.partition("-")
    try:
        result = int(low), int(high or low)
    except ValueError:
        raise argparse.ArgumentTypeError("use a number or a range, such as 1 or 0-2")
    if not 0 <= result[0] <= result[1] <= 14:
        raise argparse.ArgumentTypeError("use 0 to 14, smallest first")
    return result


def _parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="layover", description="Finds cheap one-way trips that combine a bus with a flight from another city.")
    sub = p.add_subparsers(dest="command", required=True)

    s = sub.add_parser("search", help="find trips")
    s.add_argument("origin")
    s.add_argument("destination")
    s.add_argument("start", type=date.fromisoformat, help="earliest departure, YYYY-MM-DD")
    s.add_argument("end", type=date.fromisoformat, nargs="?", help="latest arrival (default: same day)")
    s.add_argument("--adults", type=int, default=1, choices=range(1, 10), metavar="N")
    s.add_argument("--weekend", action="store_true", help="only trips from Friday afternoon to Sunday")
    s.add_argument("--friday-from", type=time.fromisoformat, default=time(16), metavar="HH:MM",
                   help="when a weekend starts (default 16:00)")
    s.add_argument("--nights", type=_nights, default=(0, 0), metavar="N or N-M",
                   help="nights in the layover city (default 0)")
    s.add_argument("--max-ride", type=float, default=5, metavar="HOURS", help="longest bus ride (default 5)")
    s.add_argument("--hour-value", type=float, default=10, metavar="EUR",
                   help="what an hour of travel is worth to you, for sorting (default 10)")
    s.add_argument("--airport-minutes", type=int, default=120, help="time at the airport before a flight (default 120)")
    s.add_argument("--delay-minutes", type=int, default=45, help="extra slack when changing (default 45)")
    s.add_argument("--details", type=int, default=30, help="flights to look up buses for (default 30)")
    s.add_argument("--top", type=int, default=8, help="trips to show per number of nights (default 8)")
    s.add_argument("--all", action="store_true", help="also show trips beaten on both price and time")
    s.add_argument("--json", action="store_true", help="print JSON")

    s.add_argument("--ignav", action="store_true",
                   help="also ask Ignav, which uses up your one-time free requests")
    s.add_argument("--max-requests", type=int, default=30, help="most Ignav requests to use (default 30)")
    return p


def _hours(hours: float) -> str:
    minutes = round(hours * 60)
    return f"{minutes // 60}h{minutes % 60:02d}"


def _print(result: Result, trips: list[Trip], q: Query, everything: bool) -> None:
    people = "1 adult" if q.adults == 1 else f"{q.adults} adults"
    print(f"\n{result.origin.name} → {result.destination.name}, {q.start:%d %b %Y} to {q.end:%d %b %Y}, "
          f"{people}, total prices")
    if not trips:
        print("\nNo trips found.")
    several = len({t.nights for t in trips}) > 1
    for n, t in enumerate(trips, 1):
        if several and (n == 1 or trips[n - 2].nights != t.nights):
            print(f"\n== {t.nights or 'No'} night{'' if t.nights == 1 else 's'} on the way ==")
        via = f"via {t.via}" if t.via else "direct" if not any(x.changes for x in t.legs) else "with a change"
        short = f", only {_hours(t.layover.total_seconds() / 3600)}" if t.layover < VISIT_FROM else ""
        stay = f", {t.nights} night{'s' if t.nights > 1 else ''} there{short} (lodging not included)" if t.nights else ""
        travel = _hours(t.travel_hours) + (" travelling" if t.travel_hours < t.elapsed_hours else " door to door")
        print(f"\n{n}. €{t.price:.0f} · {travel} · {t.depart:%a %d %b} · {via}{stay}")
        for leg in t.legs:
            _print_leg(leg)
    if trips and not everything:
        print("\nEach trip shown is the cheapest for its speed. Add --all for the rest.")
    for note in result.notes:
        print(f"Note: {note}")


def _print_leg(leg: Leg) -> None:
    if leg.mode == "transfer":
        cost = f"~€{leg.price:.0f}" if leg.price else "free"
        print(f"     ~{leg.duration.seconds // 60} min     transfer  {leg.origin} → {leg.destination}  {cost}")
        return
    changes = f", {leg.changes} change{'s' if leg.changes > 1 else ''}" if leg.changes else ""
    label = " ".join(x for x in (leg.carrier, leg.number) if x)
    print(f"     {leg.depart:%a %H:%M}–{leg.arrive:%H:%M}  {leg.mode}  {leg.origin} → {leg.destination}  "
          f"{label}{changes}  €{leg.price:.2f}")
    if leg.url:
        print(f"       {leg.url}")


def _as_json(result: Result, trips: list[Trip]) -> dict:
    return {
        "origin": result.origin.name, "destination": result.destination.name, "notes": result.notes,
        "trips": [{
            "price": t.price, "currency": "EUR", "travel_hours": round(t.travel_hours, 2),
            "elapsed_hours": round(t.elapsed_hours, 2), "via": t.via or None, "nights": t.nights,
            "legs": [{
                "mode": x.mode, "from": x.origin, "to": x.destination,
                "depart": x.depart.isoformat(), "arrive": x.arrive.isoformat(), "price": x.price,
                "url": x.url or None, "carrier": x.carrier, "number": x.number, "changes": x.changes, "estimated": x.estimated,
            } for x in t.legs]} for t in trips]}


if __name__ == "__main__":
    sys.exit(main())
