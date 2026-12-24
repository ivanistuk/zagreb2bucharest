"""FlixBus city lookup, reachable cities and fares.

These endpoints power flixbus.com but are undocumented, so they can change."""
from __future__ import annotations

import json
from dataclasses import dataclass
from datetime import date, datetime

from ..http import DAY, HOUR, Http
from ..models import Leg

API = "https://global.api.flixbus.com"


@dataclass(frozen=True)
class City:
    id: str
    name: str
    country: str
    lat: float
    lon: float
    ride_minutes: int = 0  # shortest ride from/to the city it was looked up for
    price_hint: float | None = None  # rough EUR per person
    popularity: int = 0


class FlixBus:
    def __init__(self, http: Http):
        self.http = http

    def find_city(self, query: str) -> City | None:
        found = self.http.get_json(f"{API}/search/autocomplete/cities", {
            "q": query, "lang": "en", "country": "en", "flixbus_cities_only": "false"}, 30 * DAY)
        if not found:
            return None
        c = found[0]
        return City(c["id"], c["name"], c["country"].upper(), c["location"]["lat"], c["location"]["lon"])

    def reachable(self, city: City) -> list[City]:
        data = self.http.get_json(f"{API}/cms/cities/{city.id}/reachable", {
            "language": "en-gl", "country": "EN", "limit": 3000}, 7 * DAY)
        cities = []
        for c in data.get("result", []):
            if not c.get("min_duration"):
                continue
            price = ((c.get("price") or {}).get("EUR") or {}).get("min")
            cities.append(City(c["uuid"], c.get("name") or c["slug"], c["country"],
                               c["location"]["lat"], c["location"]["lon"],
                               c["min_duration"], price, c.get("search_volume") or 0))
        return cities

    def rides(self, origin: City, destination: City, day: date, adults: int) -> list[Leg]:
        data = self.http.get_json(f"{API}/search/service/v4/search", {
            "from_city_id": origin.id, "to_city_id": destination.id,
            "departure_date": day.strftime("%d.%m.%Y"), "products": json.dumps({"adult": adults}),
            "currency": "EUR", "locale": "en", "search_by": "cities",
            "include_after_midnight_rides": 1}, 6 * HOUR)
        stations = data.get("stations") or {}
        legs = []
        for trip in data.get("trips") or []:
            for r in (trip.get("results") or {}).values():
                if r.get("status") != "available":
                    continue
                price = r["price"].get("total_with_platform_fee") or r["price"]["total"]
                legs.append(Leg(
                    "bus" if all(x.get("means_of_transport") == "bus" for x in r["legs"]) else "bus/train",
                    stations.get(r["departure"]["station_id"], {}).get("name", origin.name),
                    stations.get(r["arrival"]["station_id"], {}).get("name", destination.name),
                    datetime.fromisoformat(r["departure"]["date"]),
                    datetime.fromisoformat(r["arrival"]["date"]),
                    price, "FlixBus", changes=len(r["legs"]) - 1))
        return legs
