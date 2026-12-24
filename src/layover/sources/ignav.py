"""Ignav flight fares (https://ignav.com/docs). Each successful call uses one
request from the account; failed calls are free."""
from __future__ import annotations

import threading
import time
from datetime import date, datetime, timedelta
from typing import Any
from zoneinfo import ZoneInfo

import httpx

from ..http import DAY, HOUR, USER_AGENT, Cache, SourceError
from ..models import Leg

API = "https://ignav.com/api/fares"
COUNTER = "ignav_requests"
MARKET = "DE"  # sets the currency to EUR
MAX_SPAN = 31  # dates per calendar request
MAX_DAYS_AHEAD = 329


class BudgetReached(Exception):
    """This search has used the paid requests it was allowed."""


class InvalidPlace(SourceError):
    pass


class Ignav:
    def __init__(self, key: str, cache: Cache, budget: int = 30, client: httpx.Client | None = None):
        self.cache = cache
        self.budget = budget
        self.used = 0
        self._lock = threading.Lock()
        self._client = client or httpx.Client(timeout=60)
        self._headers = {"X-Api-Key": key, "User-Agent": USER_AGENT}

    @property
    def used_in_total(self) -> int:
        return self.cache.count(COUNTER)

    def calendar(self, origin: str, destination: str, start: date, end: date,
                 max_stops: int | None, reserve: int = 0) -> dict[date, float]:
        """Cheapest fare per departure date for one adult. Always asks for a full
        31 days, as that costs the same as one day and saves requests later.
        `reserve` is how many requests to leave for exact flight times."""
        end = min(end, date.today() + timedelta(days=MAX_DAYS_AHEAD))
        prefix = f"ignav-cal {origin}-{destination} s{max_stops} "
        prices: dict[date, float] = {}
        day = start
        while day <= end:
            cached = self.cache.get(prefix + day.isoformat())
            if cached is None:
                self._fetch_calendar(prefix, origin, destination, day, max_stops, reserve)
                cached = self.cache.get(prefix + day.isoformat()) or {"price": None}
            if cached["price"] is not None:
                prices[day] = cached["price"]
            day += timedelta(days=1)
        return prices

    def _fetch_calendar(self, prefix: str, origin: str, destination: str, start: date,
                        max_stops: int | None, reserve: int) -> None:
        last = min(start + timedelta(days=MAX_SPAN - 1), date.today() + timedelta(days=MAX_DAYS_AHEAD))
        body = {"origin": origin, "destination": destination, "market": MARKET,
                "departure_date_range": {"start": start.isoformat(), "end": last.isoformat()}}
        if max_stops is not None:
            body["max_stops"] = max_stops
        data = self._post("cheapest-dates", body, reserve)
        found = {d["departure_date"]: _eur(d["price"]) for d in data["dates"] if d.get("price")}
        days = [(start + timedelta(days=i)).isoformat() for i in range((last - start).days + 1)]
        # A month without any fare means there's no such route: remember that for longer.
        self.cache.set_many({prefix + d: {"price": found.get(d)} for d in days},
                            DAY if found else 45 * DAY)

    def flights(self, origin: str, destination: str, day: date, adults: int,
                max_stops: int | None) -> list[Leg]:
        key = f"ignav-day {origin}-{destination} {day} a{adults} s{max_stops}"
        data = self.cache.get(key)
        if data is None:
            body = {"origin": origin, "destination": destination, "adults": adults,
                    "market": MARKET, "departure_date": day.isoformat()}
            if max_stops is not None:
                body["max_stops"] = max_stops
            data = self._post("one-way", body)
            self.cache.set(key, data, 3 * HOUR)
        return [_leg(i) for i in data.get("itineraries", []) if i.get("price")]

    def _post(self, path: str, body: dict[str, Any], reserve: int = 0) -> dict[str, Any]:
        with self._lock:
            if self.used >= self.budget - reserve:
                raise BudgetReached
            self.used += 1
        try:
            data = self._send(path, body)
        except BaseException:
            with self._lock:
                self.used -= 1
            raise
        self.cache.count(COUNTER, add=1)
        return data

    def _send(self, path: str, body: dict[str, Any]) -> dict[str, Any]:
        message = "Ignav: no answer"
        for attempt in range(3):
            try:
                r = self._client.post(f"{API}/{path}", json=body, headers=self._headers)
            except httpx.TransportError as e:
                message = f"Ignav: {type(e).__name__}"
            else:
                if r.is_success:
                    return r.json()
                try:
                    error = r.json()["error"]
                except (ValueError, KeyError, TypeError):
                    error = {}
                code = error.get("code", "")
                message = f"Ignav: {code or r.status_code} {error.get('message', '')}".strip()
                if code == "invalid_airport_code":
                    raise InvalidPlace(message)
                if code != "unable_to_complete_request" and r.status_code < 500:
                    raise SourceError(message)
            time.sleep(2 * (attempt + 1))
        raise SourceError(message)


def _eur(price: dict[str, Any]) -> float:
    if price.get("currency") != "EUR":
        raise SourceError(f"Ignav: expected EUR but got {price.get('currency')}")
    return float(price["amount"])


def _leg(itinerary: dict[str, Any]) -> Leg:
    segments = itinerary["outbound"]["segments"]
    first, last = segments[0], segments[-1]
    return Leg(
        "flight", first["departure_airport"], last["arrival_airport"],
        _utc(first["departure_time_utc"], first["departure_timezone"]),
        _utc(last["arrival_time_utc"], last["arrival_timezone"]),
        _eur(itinerary["price"]), itinerary["outbound"].get("carrier") or first["marketing_carrier_name"],
        " + ".join(f"{s['marketing_carrier_code']}{s['flight_number']}" for s in segments),
        changes=len(segments) - 1)


def _utc(stamp: str, tz: str) -> datetime:
    return datetime.fromisoformat(stamp.replace("Z", "+00:00")).astimezone(ZoneInfo(tz))
