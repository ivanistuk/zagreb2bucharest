"""Ryanair's fare finder. Undocumented, so it can change. Free to query."""
from __future__ import annotations

import calendar
from datetime import date, datetime

from ..geo import Airport
from ..http import HOUR, Http
from ..models import Leg

API = "https://www.ryanair.com/api/farfnd/v4/oneWayFares"


class Ryanair:
    def __init__(self, http: Http):
        self.http = http

    def destinations(self, origin: Airport, start: date, end: date) -> set[str]:
        """Airports with at least one fare on sale in the period."""
        data = self.http.get_json(API, {
            "departureAirportIataCode": origin.iata, "currency": "EUR", "limit": 300,
            "outboundDepartureDateFrom": start.isoformat(),
            "outboundDepartureDateTo": end.isoformat()}, 24 * HOUR)
        return {f["outbound"]["arrivalAirport"]["iataCode"] for f in data.get("fares", [])}

    def cheapest_per_day(self, origin: Airport, destination: Airport,
                         start: date, end: date, adults: int) -> list[Leg]:
        """The cheapest flight of each day; dearer flights that day aren't listed."""
        legs = []
        for month in _months(start, end):
            data = self.http.get_json(f"{API}/{origin.iata}/{destination.iata}/cheapestPerDay", {
                "outboundMonthOfDate": month.isoformat(), "currency": "EUR"}, 6 * HOUR)
            for f in data["outbound"]["fares"]:
                if not f.get("price") or f.get("soldOut") or f.get("unavailable"):
                    continue
                if not start <= date.fromisoformat(f["day"]) <= end:
                    continue
                legs.append(Leg(
                    "flight", origin.iata, destination.iata,
                    datetime.fromisoformat(f["departureDate"]).replace(tzinfo=origin.tz),
                    datetime.fromisoformat(f["arrivalDate"]).replace(tzinfo=destination.tz),
                    round(f["price"]["value"] * adults, 2), "Ryanair"))
        return legs


def _months(start: date, end: date) -> list[date]:
    months = [start.replace(day=1)]
    while (last := months[-1]).replace(day=calendar.monthrange(last.year, last.month)[1]) < end:
        months.append(date(last.year + last.month // 12, last.month % 12 + 1, 1))
    return months
