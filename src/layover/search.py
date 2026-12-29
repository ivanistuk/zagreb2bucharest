"""Finds one-way trips: straight there, or a bus combined with a flight.

    flight            home airport -> destination
    bus               home city    -> destination
    bus + flight      home city    -> layover city -> destination
    flight + bus      home airport -> layover city -> destination

Flights through every layover city are compared first. Buses are looked up only
for the best-looking ones."""
from __future__ import annotations

from collections import defaultdict
from collections.abc import Callable, Iterable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta
from typing import Any

from .geo import AT_AIRPORT_KM, Airport, airports, airports_near, distance_km, transfer_estimate
from .http import SourceError
from .models import Leg, Trip, nights_between
from .sources.flixbus import City, FlixBus
from .sources.ignav import BudgetReached, Ignav, InvalidPlace
from .sources.kiwi import Kiwi
from .sources.ryanair import Ryanair

HOME_AIRPORT_KM = 45  # airports this close belong to the city itself
HUB_AIRPORT_KM = 65  # how far a layover city's airport may be from its bus stop
EXIT_MINUTES = 30  # from landing to leaving the airport
CITY_KM = 20  # roughly from an airport to its city, if that is unknown
FAR_KM = 100  # farther than any airport is from its city
BEFORE_RIDE = 15  # at the stop before a bus leaves
# City-wide codes Ignav accepts. It doesn't know Bucharest's (BUH).
METRO = {"LHR": "LON", "LGW": "LON", "STN": "LON", "LTN": "LON",
         "CDG": "PAR", "ORY": "PAR", "FCO": "ROM", "CIA": "ROM", "MXP": "MIL", "LIN": "MIL"}


@dataclass(frozen=True)
class Query:
    origin: str
    destination: str
    start: date
    end: date
    adults: int = 1
    max_ride_hours: float = 5
    min_nights: int = 0
    max_nights: int = 0
    weekend: bool = False
    friday_from: time = time(16)
    airport_minutes: int = 120  # at the airport before departure
    delay_minutes: int = 45  # slack for a late bus or plane between tickets
    value_per_hour: float = 10
    details: int = 30  # how many flights to look up buses for
    paid_details: int = 6  # how many dates get exact times from Ignav


@dataclass(frozen=True)
class Hub:
    """A layover city: its airport plus the bus stops that serve it."""

    airport: Airport
    stops: tuple[tuple[City, float], ...]  # (stop, km to the airport)

    @property
    def name(self) -> str:
        return max(self.stops, key=lambda s: s[0].popularity)[0].name

    @property
    def ride_minutes(self) -> int:
        return min(c.ride_minutes for c, _ in self.stops)

    @property
    def price_hint(self) -> float:
        return min((c.price_hint for c, _ in self.stops if c.price_hint), default=25)


@dataclass(frozen=True)
class Candidate:
    """A flight date worth a closer look."""

    origins: tuple[Airport, ...]
    destinations: tuple[Airport, ...]
    day: date
    fare: float
    bus_first: Hub | None = None
    bus_last: Hub | None = None
    known: Leg | None = None  # set when the source already gave exact times

    @property
    def group(self) -> str:
        hub = self.bus_first or self.bus_last
        return f"{'>' if self.bus_first else '<'}{hub.airport.iata}" if hub else "direct"


@dataclass
class Result:
    origin: City
    destination: City
    trips: list[Trip] = field(default_factory=list)
    hubs: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)


class Search:
    def __init__(self, flixbus: FlixBus, kiwi: Kiwi, ryanair: Ryanair, ignav: Ignav | None = None,
                 log: Callable[[str], None] = lambda _: None):
        self.flixbus = flixbus
        self.kiwi = kiwi
        self.ryanair = ryanair
        self.ignav = ignav
        self.log = log
        self.notes: list[str] = []

    def run(self, q: Query) -> Result:
        self.notes = []
        origin, destination = self._city(q.origin), self._city(q.destination)
        result = Result(origin, destination, notes=self.notes)
        home = tuple(a for a, _ in airports_near(origin.lat, origin.lon, HOME_AIRPORT_KM))
        away = tuple(a for a, _ in airports_near(destination.lat, destination.lon, HOME_AIRPORT_KM))

        self.log(f"Finding cities within {q.max_ride_hours:g} h of {origin.name} and {destination.name}")
        near_home, near_away = self.flixbus.reachable(origin), self.flixbus.reachable(destination)
        first = self._hubs(near_home, q, exclude=home + away)
        last = self._hubs(near_away, q, exclude=home + away)
        result.hubs = [h.name for h in first] + [h.name for h in last]

        self.log(f"Comparing flights via {len(first) + len(last)} layover airports")
        candidates = self._candidates(q, home, away, first, last)
        chosen = shortlist(candidates, q)
        self.log(f"Matching buses with the best {len(chosen)} of {len(candidates)} flights")
        with ThreadPoolExecutor(4) as pool:
            batches = pool.map(lambda c: self._assemble(c, q, origin, destination), chosen)
            trips = [t for batch in batches for t in batch]

        direct = next((c for c in near_home if c.id == destination.id), None)
        if direct and direct.ride_minutes <= q.max_ride_hours * 60 and q.min_nights == 0:
            for day in flight_days(q):
                trips += [Trip((leg,)) for leg in self._rides(origin, destination, day, q)]

        unique: dict[tuple, Trip] = {}
        for trip in trips:
            # Two sources can sell the same flight: keep the cheaper offer.
            key = tuple((x.mode, x.origin, x.destination, x.depart, x.arrive) for x in trip.legs)
            if allowed(trip, q) and (key not in unique or trip.price < unique[key].price):
                unique[key] = trip
        result.trips = sorted(unique.values(), key=lambda t: t.score(q.value_per_hour))
        if not result.trips and candidates:
            self._note("There are flights, but no bus fits them within your limits. "
                       "Try a longer --max-ride, or allow a night with --nights 0-1.")
        return result

    # --- places ---------------------------------------------------------------

    def _city(self, name: str) -> City:
        city = self.flixbus.find_city(name)
        if not city:
            raise SourceError(f"FlixBus doesn't know a city called {name!r}")
        return city

    @staticmethod
    def _hubs(cities: Iterable[City], q: Query, exclude: tuple[Airport, ...]) -> list[Hub]:
        stops: dict[str, list[tuple[City, float]]] = defaultdict(list)
        for city in cities:
            if city.ride_minutes <= q.max_ride_hours * 60:
                for airport, km in airports_near(city.lat, city.lon, HUB_AIRPORT_KM):
                    if airport not in exclude:
                        stops[airport.iata].append((city, km))
        hubs = []
        for iata, found in stops.items():
            # The stop nearest the airport, and the biggest city around it.
            nearest = min(found, key=lambda s: s[1])
            biggest = max(found, key=lambda s: s[0].popularity)
            hubs.append(Hub(airports()[iata], tuple(dict.fromkeys((nearest, biggest)))))
        return sorted(hubs, key=lambda h: (not h.airport.large, h.ride_minutes))

    # --- step 1: flights ----------------------------------------------------------

    def _candidates(self, q: Query, home: tuple[Airport, ...], away: tuple[Airport, ...],
                    first: list[Hub], last: list[Hub]) -> list[Candidate]:
        days = flight_days(q)
        if not days:
            return []
        routes: list[tuple[tuple[Airport, ...], tuple[Airport, ...], Hub | None, Hub | None]] = []
        if q.min_nights == 0:
            routes.append((home, away, None, None))
        # Alternate between both ends so a small budget still covers each of them.
        for i in range(max(len(first), len(last))):
            routes += [((h.airport,), away, h, None) for h in first[i:i + 1]]
            routes += [(home, (h.airport,), None, h) for h in last[i:i + 1]]
        routes = [r for r in routes if r[0] and r[1]]

        with ThreadPoolExecutor(4) as pool:
            others = pool.map(lambda r: self._route_candidates(q, days, *r), routes)
            kiwi = self._kiwi_candidates(q, days, home, away, first, last)
            return kiwi + [c for batch in others for c in batch]

    def _kiwi_candidates(self, q: Query, days: list[date], home: tuple[Airport, ...], away: tuple[Airport, ...],
                         first: list[Hub], last: list[Hub]) -> list[Candidate]:
        """One search covers all layover airports at the same end of the trip."""
        firsts, lasts = {h.airport.iata: h for h in first}, {h.airport.iata: h for h in last}
        out = []
        if q.min_nights == 0:
            for leg in self._kiwi(home, away, days, q, vary=None):
                out.append(Candidate(home, away, leg.depart.date(), leg.price, known=leg))
        for leg in self._kiwi(tuple(h.airport for h in first), away, days, q):
            out.append(Candidate((), away, leg.depart.date(), leg.price, firsts[leg.origin], None, leg))
        for leg in self._kiwi(home, tuple(h.airport for h in last), days, q, vary="destinations"):
            out.append(Candidate(home, (), leg.depart.date(), leg.price, None, lasts[leg.destination], leg))
        return out

    def _route_candidates(self, q: Query, days: list[date], origins: tuple[Airport, ...],
                          destinations: tuple[Airport, ...], bus_first: Hub | None,
                          bus_last: Hub | None) -> list[Candidate]:
        wanted = set(days)
        out = []
        for a in origins:
            for b in destinations:
                for leg in self._ryanair(a, b, days, q.adults):
                    if leg.depart.date() in wanted:
                        out.append(Candidate((a,), (b,), leg.depart.date(), leg.price,
                                             bus_first, bus_last, leg))
        hub = bus_first or bus_last
        # Minor airports rarely have a useful flight, so don't spend requests on them.
        if self.ignav and (not hub or hub.airport.large):
            # Connecting flights are only worth it from home; via a hub, fly direct.
            stops = 0 if hub else None
            fares = self._calendar(origins, destinations, days, stops)
            out += [Candidate(origins, destinations, day, fare * q.adults, bus_first, bus_last)
                    for day, fare in fares.items() if day in wanted]
        return out

    def _kiwi(self, origins: tuple[Airport, ...], destinations: tuple[Airport, ...], days: list[date],
              q: Query, vary: str | None = "origins") -> list[Leg]:
        if not origins or not destinations:
            return []
        weekdays = sorted({d.weekday() for d in days}) if q.weekend else None
        try:
            if vary:
                return self.kiwi.flights(origins, destinations, days[0], days[-1], q.adults, weekdays, vary)
            return self.kiwi.connections(origins, destinations, days[0], days[-1], q.adults, weekdays)
        except SourceError as e:
            self._note(f"Kiwi flights are incomplete ({e}). Try again later, or add --ignav.")
            return []

    def _ryanair(self, a: Airport, b: Airport, days: list[date], adults: int) -> list[Leg]:
        try:
            if b.iata not in self.ryanair.destinations(a, days[0], days[-1]):
                return []
            return self.ryanair.cheapest_per_day(a, b, days[0], days[-1], adults)
        except SourceError as e:
            self._note(f"Ryanair fares are incomplete ({e})")
            return []

    def _calendar(self, origins: tuple[Airport, ...], destinations: tuple[Airport, ...],
                  days: list[date], stops: int | None) -> dict[date, float]:
        reserve = min(Query.paid_details, self.ignav.budget // 2)
        best: dict[date, float] = {}
        for fares in self._ask_ignav(origins, destinations, lambda a, b: self.ignav.calendar(
                a, b, days[0], days[-1], stops, reserve)):
            for day, fare in fares.items():
                best[day] = min(fare, best.get(day, fare))
        return best

    def _ask_ignav(self, origins: tuple[Airport, ...], destinations: tuple[Airport, ...],
                   ask: Callable[[str, str], Any]) -> list[Any]:
        """Ask for every pair of cities, or of airports if a city code is unknown."""
        answers = []
        try:
            try:
                for a in _codes(origins):
                    for b in _codes(destinations):
                        answers.append(ask(a, b))
            except InvalidPlace:
                answers = []
                for a in origins:
                    for b in destinations:
                        try:
                            answers.append(ask(a.iata, b.iata))
                        except InvalidPlace as e:
                            self._ignav_note(e)
        except (BudgetReached, SourceError) as e:
            self._ignav_note(e)
        return answers

    # --- step 2: exact trips ------------------------------------------------------

    def _assemble(self, c: Candidate, q: Query, origin: City, destination: City) -> list[Trip]:
        flights = [c.known] if c.known else self._exact(c, q)
        trips = []
        for flight in flights:
            a, b = airports().get(flight.origin), airports().get(flight.destination)
            if not a or not b:
                continue
            before = [_to_airport(origin, a, flight, q)] if not c.bus_first else None
            after = [_from_airport(destination, b, flight, q)] if not c.bus_last else None
            if c.bus_first:
                for ride, stop, km in self._hub_rides(c.bus_first, flight, q, origin, None):
                    nights = nights_between(ride.arrive, flight.depart)
                    town = self._town(c.bus_first, a, km) if nights else None
                    if town:  # from a stop at the airport, it's into the city and back
                        into = _transfer(a.iata, town[0], ride.arrive, town[1], q)
                        back = _before_flight(town[0], a, flight, town[1], q)
                        if into.arrive <= back.depart:
                            trips.append(Trip((ride, into, back, flight, *after), town[0], nights,
                                              back.depart - into.arrive))
                            continue
                    move = _transfer(stop.name, a.iata, ride.arrive, km, q)
                    ready = move.arrive + timedelta(minutes=q.delay_minutes + q.airport_minutes)
                    if ready <= flight.depart:
                        if nights:  # head for the airport on the day of the flight
                            move = _before_flight(stop.name, a, flight, km, q)
                        trips.append(Trip((ride, move, flight, *after), c.bus_first.name, nights,
                                          move.depart - ride.arrive))
            elif c.bus_last:
                for ride, stop, km in self._hub_rides(c.bus_last, flight, q, None, destination):
                    nights = nights_between(flight.arrive, ride.depart)
                    landed = flight.arrive + timedelta(minutes=EXIT_MINUTES)
                    town = self._town(c.bus_last, b, km) if nights else None
                    if town:
                        into = _transfer(b.iata, town[0], landed, town[1], q)
                        back = _transfer(town[0], b.iata, ride.depart - timedelta(minutes=BEFORE_RIDE) - into.duration,
                                         town[1], q)
                        if into.arrive <= back.depart:
                            trips.append(Trip((*before, flight, into, back, ride), town[0], nights,
                                              back.depart - into.arrive))
                            continue
                    move = _transfer(b.iata, stop.name, landed, km, q)
                    if move.arrive + timedelta(minutes=q.delay_minutes) <= ride.depart:
                        trips.append(Trip((*before, flight, move, ride), c.bus_last.name, nights,
                                          ride.depart - move.arrive))
            else:
                trips.append(Trip((*before, flight, *after)))
        return trips

    def _town(self, hub: Hub, airport: Airport, km: float) -> tuple[str, float] | None:
        """Where to spend a night if the bus stops at the airport itself: the city, and
        how far that is. None for a stop in the city."""
        if km >= AT_AIRPORT_KM:
            return None
        far = max(km for _, km in hub.stops)
        if far >= AT_AIRPORT_KM:
            return hub.name, far
        try:
            city = self.flixbus.find_city(airport.city)
        except SourceError:
            city = None
        away = distance_km(city.lat, city.lon, airport.lat, airport.lon) if city else CITY_KM
        # Farther away, it's another city of the same name.
        return airport.city, max(away if away <= FAR_KM else CITY_KM, AT_AIRPORT_KM)

    def _exact(self, c: Candidate, q: Query) -> list[Leg]:
        stops = 0 if c.bus_first or c.bus_last else None
        accepted_from = {a.iata for a in c.origins}
        accepted_to = {a.iata for a in c.destinations}
        answers = self._ask_ignav(c.origins, c.destinations, lambda a, b: self.ignav.flights(
            a, b, c.day, q.adults, stops))
        return [x for legs in answers for x in legs
                if x.origin in accepted_from and x.destination in accepted_to]

    def _hub_rides(self, hub: Hub, flight: Leg, q: Query, origin: City | None,
                   destination: City | None) -> Iterable[tuple[Leg, City, float]]:
        """Buses to the hub before the flight, or from the hub after it."""
        for stop, km in hub.stops:
            if origin:
                base = flight.depart.date()
                # One extra day back catches night buses that arrive that morning.
                days = [base - timedelta(days=n) for n in range(q.min_nights, q.max_nights + 2)]
                pair = (origin, stop)
            else:
                base = flight.arrive.date()
                days = [base + timedelta(days=n) for n in range(q.min_nights, q.max_nights + 2)]
                pair = (stop, destination)
            for day in days:
                if q.start <= day <= q.end:
                    for ride in self._rides(*pair, day, q):
                        yield ride, stop, km

    def _rides(self, a: City, b: City, day: date, q: Query) -> list[Leg]:
        try:
            rides = self.flixbus.rides(a, b, day, q.adults)
        except SourceError as e:
            self._note(f"Bus times are incomplete ({e})")
            return []
        return [r for r in rides if r.duration <= timedelta(hours=q.max_ride_hours)]

    # --- notes ----------------------------------------------------------------------

    def _note(self, text: str) -> None:
        if text not in self.notes:
            self.notes.append(text)

    def _ignav_note(self, e: Exception) -> None:
        if isinstance(e, BudgetReached):
            self._note(f"Stopped at the limit of {self.ignav.budget} Ignav requests, so some "
                       "routes weren't checked. Run it again to continue, or raise --max-requests.")
        else:
            self._note(f"Some flights are missing ({e})")


# --- helpers without any network access -----------------------------------------------


def flight_days(q: Query) -> list[date]:
    days = [q.start + timedelta(days=i) for i in range((q.end - q.start).days + 1)]
    return [d for d in days if not q.weekend or d.weekday() >= 4]


def shortlist(candidates: list[Candidate], q: Query) -> list[Candidate]:
    """The best-looking flights by rough price and time, at most a third of them
    through any one layover city."""

    def rough(c: Candidate) -> float:
        hub = c.bus_first or c.bus_last
        flying = c.known.duration.total_seconds() / 3600 if c.known else 2
        if not hub:
            return c.fare + q.value_per_hour * (flying + 4)
        minutes = hub.ride_minutes + transfer_estimate(min(km for _, km in hub.stops))[0]
        return c.fare + hub.price_hint * q.adults + q.value_per_hour * (minutes / 60 + flying + 4)

    # Don't pay to look up a day where a free source already has as good a fare.
    free_fares = {(c.group, c.day): c.fare for c in candidates if c.known}
    candidates = [c for c in candidates
                  if c.known or c.fare + 1 < free_fares.get((c.group, c.day), float("inf"))]

    chosen = []
    for free, limit in ((True, q.details), (False, q.paid_details)):
        per_group: dict[str, int] = defaultdict(int)
        taken = 0
        for c in sorted((c for c in candidates if bool(c.known) is free), key=lambda c: (rough(c), c.day)):
            if taken < limit and per_group[c.group] < max(2, limit // 3):
                per_group[c.group] += 1
                taken += 1
                chosen.append(c)
    return chosen


def allowed(trip: Trip, q: Query) -> bool:
    if trip.depart.date() < q.start or trip.arrive.date() > q.end:
        return False
    if trip.via and not q.min_nights <= trip.nights <= q.max_nights:
        return False
    if q.weekend:
        friday = trip.depart.date() - timedelta(days=trip.depart.weekday() - 4)
        opens = datetime.combine(friday, q.friday_from, trip.depart.tzinfo)
        return trip.depart >= opens and trip.arrive.date() <= friday + timedelta(days=2)
    return True


def _codes(group: tuple[Airport, ...]) -> list[str]:
    """Use one city-wide code where several airports share it, to save requests."""
    shared = defaultdict(int)
    for a in group:
        shared[METRO.get(a.iata, a.iata)] += 1
    return list(dict.fromkeys(
        METRO[a.iata] if a.iata in METRO and shared[METRO[a.iata]] > 1 else a.iata for a in group))


def _transfer(a: str, b: str, start: datetime, km: float, q: Query) -> Leg:
    minutes, price = transfer_estimate(km)
    return Leg("transfer", a, b, start, start + timedelta(minutes=minutes),
               round(price * q.adults, 2), estimated=True)


def _to_airport(city: City, airport: Airport, flight: Leg, q: Query) -> Leg:
    return _before_flight(city.name, airport, flight, distance_km(city.lat, city.lon, airport.lat, airport.lon), q)


def _before_flight(place: str, airport: Airport, flight: Leg, km: float, q: Query) -> Leg:
    start = flight.depart - timedelta(minutes=q.airport_minutes + transfer_estimate(km)[0])
    return _transfer(place, airport.iata, start, km, q)


def _from_airport(city: City, airport: Airport, flight: Leg, q: Query) -> Leg:
    km = distance_km(city.lat, city.lon, airport.lat, airport.lon)
    return _transfer(airport.iata, city.name, flight.arrive + timedelta(minutes=EXIT_MINUTES), km, q)
