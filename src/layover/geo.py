from __future__ import annotations

import csv
import math
from dataclasses import dataclass
from functools import lru_cache
from importlib import resources
from zoneinfo import ZoneInfo

AT_AIRPORT_KM = 3  # a bus stop this close is at the airport itself

_TZ = {
    "AL": "Europe/Tirane", "AM": "Asia/Yerevan", "AT": "Europe/Vienna", "AZ": "Asia/Baku",
    "BA": "Europe/Sarajevo", "BE": "Europe/Brussels", "BG": "Europe/Sofia", "CH": "Europe/Zurich",
    "CY": "Asia/Nicosia", "CZ": "Europe/Prague", "DE": "Europe/Berlin", "DK": "Europe/Copenhagen",
    "EE": "Europe/Tallinn", "EG": "Africa/Cairo", "ES": "Europe/Madrid", "FI": "Europe/Helsinki",
    "FO": "Atlantic/Faroe", "FR": "Europe/Paris", "GB": "Europe/London", "GE": "Asia/Tbilisi",
    "GG": "Europe/Guernsey", "GI": "Europe/Gibraltar", "GR": "Europe/Athens", "HR": "Europe/Zagreb",
    "HU": "Europe/Budapest", "IE": "Europe/Dublin", "IL": "Asia/Jerusalem", "IM": "Europe/Isle_of_Man",
    "IS": "Atlantic/Reykjavik", "IT": "Europe/Rome", "JE": "Europe/Jersey", "LT": "Europe/Vilnius",
    "LU": "Europe/Luxembourg", "LV": "Europe/Riga", "MA": "Africa/Casablanca", "MD": "Europe/Chisinau",
    "ME": "Europe/Podgorica", "MK": "Europe/Skopje", "MT": "Europe/Malta", "NL": "Europe/Amsterdam",
    "NO": "Europe/Oslo", "PL": "Europe/Warsaw", "PT": "Europe/Lisbon", "RO": "Europe/Bucharest",
    "RS": "Europe/Belgrade", "SE": "Europe/Stockholm", "SI": "Europe/Ljubljana", "SK": "Europe/Bratislava",
    "TN": "Africa/Tunis", "TR": "Europe/Istanbul", "UA": "Europe/Kyiv", "XK": "Europe/Belgrade",
}


@dataclass(frozen=True)
class Airport:
    iata: str
    name: str
    city: str
    country: str
    lat: float
    lon: float
    large: bool

    @property
    def tz(self) -> ZoneInfo:
        if self.country == "ES" and self.lon < -12:
            return ZoneInfo("Atlantic/Canary")
        if self.country == "PT" and self.lon < -20:
            return ZoneInfo("Atlantic/Azores")
        return ZoneInfo(_TZ[self.country])


@lru_cache
def airports() -> dict[str, Airport]:
    text = resources.files("layover").joinpath("data/airports.csv").read_text("utf-8")
    return {
        r["iata"]: Airport(r["iata"], r["name"], r["city"], r["country"],
                           float(r["lat"]), float(r["lon"]), r["size"] == "large")
        for r in csv.DictReader(text.splitlines())
    }


def distance_km(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    p1, p2 = math.radians(lat1), math.radians(lat2)
    a = (math.sin((p2 - p1) / 2) ** 2
         + math.cos(p1) * math.cos(p2) * math.sin(math.radians(lon2 - lon1) / 2) ** 2)
    return 12742 * math.asin(math.sqrt(a))


def airports_near(lat: float, lon: float, radius_km: float) -> list[tuple[Airport, float]]:
    """Airports within the radius, nearest first."""
    found = [(a, distance_km(lat, lon, a.lat, a.lon)) for a in airports().values()]
    return sorted((x for x in found if x[1] <= radius_km), key=lambda x: x[1])


def transfer_estimate(km: float) -> tuple[int, float]:
    """Rough (minutes, EUR per person) by public transport between a city's
    centre or bus station and an airport `km` away in a straight line."""
    if km < AT_AIRPORT_KM:  # the bus stops at the airport itself
        return 10, 0.0
    return round(15 + 1.8 * km), round(1.5 + 0.17 * km, 1)
