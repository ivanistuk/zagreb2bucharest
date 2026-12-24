"""Kiwi.com's public flight search server (https://www.kiwi.com/pages/mcp/).

Free and without a key. It's made for AI assistants and can change without
notice, so keep the load low. Kiwi's terms rule out commercial use."""
from __future__ import annotations

import json
from collections.abc import Iterable, Sequence
from datetime import date, datetime, timedelta
from typing import Any

from ..geo import Airport, airports, distance_km
from ..http import HOUR, Http, SourceError, TemporaryError
from ..models import Leg

API = "https://mcp.kiwi.com"
PAGE = 15  # the most results one search returns, cheapest first
PERIOD = 14  # days per search for an airport with many flights
MOST_AIRPORTS = 25  # Kiwi refuses longer lists


class Kiwi:
    def __init__(self, http: Http):
        self.http = http

    def flights(self, origins: Sequence[Airport], destinations: Sequence[Airport], start: date, end: date,
                adults: int, weekdays: Iterable[int] | None = None, vary: str = "origins") -> list[Leg]:
        """The cheapest direct flights for each airport on the `vary` side.

        One search covers them all. If its page is full, the airports on it get
        their own searches, and the rest are searched again without them."""
        pending = list(origins if vary == "origins" else destinations)
        if len(pending) > MOST_AIRPORTS:
            parts = [pending[i:i + MOST_AIRPORTS] for i in range(0, len(pending), MOST_AIRPORTS)]
            return [leg for part in parts for leg in self.flights(
                *((part, destinations) if vary == "origins" else (origins, part)), start, end, adults, weekdays, vary)]
        legs: list[Leg] = []

        def ask(some: Sequence[Airport], first: date, last: date) -> int:
            pair = (some, destinations) if vary == "origins" else (origins, some)
            found = self._search(_query(*pair, first, last, adults, 0, weekdays))
            legs.extend(leg for i in found if (leg := _leg(i)))
            return len(found)

        while pending:
            seen = len(legs)
            if ask(pending, start, end) < PAGE:
                break
            busy = {x.origin if vary == "origins" else x.destination for x in legs[seen:]}
            # Asked for Venice, Kiwi also offers Treviso. If that's all it does, Venice counts
            # as searched, or this would never end.
            done = [a for a in pending if a.iata in busy] or [min(
                pending, key=lambda a: min((_km(a, b) for b in busy), default=0))]
            for airport in done:
                for first, last in _periods(start, end):
                    ask([airport], first, last)
            pending = [a for a in pending if a not in done]
        return _unique(legs)

    def connections(self, origins: Sequence[Airport], destinations: Sequence[Airport], start: date, end: date,
                    adults: int, weekdays: Iterable[int] | None = None) -> list[Leg]:
        """The cheapest and the quickest flights with at most one change."""
        query = _query(origins, destinations, start, end, adults, 1, weekdays)
        found = self._search(query) + self._search(query | {"sort": "duration"})
        return _unique(leg for i in found if (leg := _leg(i)))

    def _search(self, query: dict[str, Any]) -> list[dict[str, Any]]:
        body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                "params": {"name": "search-flight", "arguments": query}}
        return self.http.post(API, body, _itineraries, 6 * HOUR)


def _km(a: Airport, iata: str) -> float:
    b = airports()[iata]
    return distance_km(a.lat, a.lon, b.lat, b.lon)


def _query(origins: Sequence[Airport], destinations: Sequence[Airport], start: date, end: date,
           adults: int, max_stops: int, weekdays: Iterable[int] | None) -> dict[str, Any]:
    query = {
        "flyFrom": ",".join(a.iata for a in origins), "flyTo": ",".join(a.iata for a in destinations),
        "departureDate": f"{start:%d/%m/%Y}", "departureDateTo": f"{end:%d/%m/%Y}",
        "adults": adults, "currency": "EUR", "max_sector_stopovers": max_stops}
    if weekdays is not None:
        query["fly_days"] = ",".join(str((d + 1) % 7) for d in weekdays)  # Kiwi counts from Sunday
    return query


def _periods(start: date, end: date) -> Iterable[tuple[date, date]]:
    while start <= end:
        yield start, min(end, start + timedelta(days=PERIOD - 1))
        start += timedelta(days=PERIOD)


def _unique(legs: Iterable[Leg]) -> list[Leg]:
    return list({(x.origin, x.number, x.depart): x for x in legs}.values())


def _itineraries(text: str) -> list[dict[str, Any]]:
    events = [line[6:] for line in text.splitlines() if line.startswith("data: ")]
    try:
        answer = json.loads(events[-1] if events else text)
        if "error" in answer or answer["result"].get("isError"):
            raise SourceError("Kiwi: the search was refused")
        result = answer["result"]
        data = result.get("structuredContent") or json.loads(result["content"][0]["text"])
        if data.get("error"):  # comes and goes when searches follow each other quickly
            raise TemporaryError(f"Kiwi: {data['error']}")
        return data["itineraries"]
    except (ValueError, KeyError, IndexError, TypeError, AttributeError) as e:
        raise SourceError(f"Kiwi: unexpected answer ({type(e).__name__})") from e


def _leg(itinerary: dict[str, Any]) -> Leg | None:
    trip = itinerary["outbound"]
    a, b = airports().get(trip["from"]), airports().get(trip["to"])
    if not a or not b:
        return None
    segments = trip["segments"]
    return Leg(
        "flight", a.iata, b.iata,
        datetime.fromisoformat(trip["departureTime"]).replace(tzinfo=a.tz),
        datetime.fromisoformat(trip["arrivalTime"]).replace(tzinfo=b.tz),
        float(itinerary["price"]), " + ".join(dict.fromkeys(s["carrierName"] for s in segments)),
        " + ".join(s["flightNumber"] for s in segments), changes=len(segments) - 1,
        url=itinerary.get("bookingUrl") or "")
