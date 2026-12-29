from datetime import date, datetime, timedelta, timezone

import httpx
import pytest

from layover.geo import airports
import layover.search
from layover.http import Cache, Http, SourceError
from layover.models import Leg, Trip, best_by_nights, nights_between, pareto
from layover.search import Candidate, Hub, Query, Search, allowed, shortlist
from layover.sources.flixbus import City
from layover.sources.ignav import BudgetReached, Ignav, InvalidPlace
from layover.sources.kiwi import Kiwi
from layover.sources.ryanair import _months

CET = timezone(timedelta(hours=1))
MONDAY = date.today() + timedelta(days=30 + (7 - (date.today() + timedelta(days=30)).weekday()) % 7)
FRIDAY = MONDAY + timedelta(days=4)

ZAGREB = City("zag", "Zagreb", "HR", 45.803, 15.992)
BUCHAREST = City("buh", "Bucharest", "RO", 44.433, 26.103)
BUDAPEST = City("bud", "Budapest", "HU", 47.474, 19.098, 235, 16, 900)


def at(day, hhmm, tz=CET):
    return datetime.combine(day, datetime.strptime(hhmm, "%H:%M").time(), tz)


def bus(day, start, end, price=17.0):
    return Leg("bus", "Zagreb", "Budapest Népliget", at(day, start), at(day, end), price, "FlixBus")


def flight(day, start, end, price=30.0, a="BUD", b="BBU", number="W63001"):
    return Leg("flight", a, b, at(day, start), at(day, end), price, "Wizz Air", number)


def trip(price, hours, start=None):
    start = start or at(FRIDAY, "08:00")
    return Trip((Leg("bus", "a", "b", start, start + timedelta(hours=hours), price),))


class FakeFlix:
    def __init__(self, rides):
        self._rides = rides

    def find_city(self, name):
        return {"Zagreb": ZAGREB, "Bucharest": BUCHAREST}.get(name)

    def reachable(self, city):
        return [BUDAPEST] if city is ZAGREB else []

    def rides(self, a, b, day, adults):
        return [r for r in self._rides if r.depart.date() == day] if (a, b) == (ZAGREB, BUDAPEST) else []


class NoRyanair:
    def destinations(self, *_):
        return set()


class FakeKiwi:
    def __init__(self, flights=()):
        self._flights = flights

    def flights(self, origins, destinations, start, end, adults, weekdays=None, vary="origins"):
        a, b = {x.iata for x in origins}, {x.iata for x in destinations}
        return [f for f in self._flights if f.origin in a and f.destination in b and start <= f.depart.date() <= end]

    def connections(self, origins, destinations, start, end, adults, weekdays=None):
        return self.flights(origins, destinations, start, end, adults)


class FakeIgnav:
    budget = 30

    def __init__(self, flights, unknown=()):
        self._flights, self.unknown, self.asked = flights, unknown, []

    def calendar(self, a, b, start, end, stops, reserve=0):
        self.asked.append((a, b))
        if b in self.unknown:
            raise InvalidPlace("Ignav: invalid_airport_code")
        out = {}
        for f in self._flights:
            if f.origin == a and b in ("BUH", f.destination) and start <= f.depart.date() <= end:
                out[f.depart.date()] = f.price
        return out

    def flights(self, a, b, day, adults, stops):
        if b in self.unknown:
            raise InvalidPlace("Ignav: invalid_airport_code")
        return [f for f in self._flights if f.origin == a and f.depart.date() == day
                and b in ("BUH", f.destination)]


def search(rides, flights, ignav=None, **options):
    q = Query("Zagreb", "Bucharest", MONDAY, MONDAY + timedelta(days=6), **options)
    kiwi = FakeKiwi(() if ignav else flights)
    return Search(FakeFlix(rides), kiwi, NoRyanair(), ignav).run(q)


def test_finds_bus_plus_flight_via_budapest():
    (found,) = search([bus(FRIDAY, "07:30", "12:20")], [flight(FRIDAY, "18:00", "19:30")]).trips
    assert found.via == "Budapest" and found.nights == 0
    assert [x.mode for x in found.legs] == ["bus", "transfer", "flight", "transfer"]
    assert found.price > 47  # both tickets plus airport transfers


@pytest.mark.parametrize("unknown,asked", [((), {("BUD", "BUH")}), (("BUH",), {("BUD", "BBU"), ("BUD", "OTP")})])
def test_ignav_city_code_and_its_fallback(monkeypatch, unknown, asked):
    monkeypatch.setattr(layover.search, "METRO", {"BBU": "BUH", "OTP": "BUH"})
    flights = [flight(FRIDAY, "18:00", "19:30")]
    ignav = FakeIgnav(flights, unknown)
    assert len(search([bus(FRIDAY, "07:30", "12:20")], flights, ignav).trips) == 1
    assert asked <= set(ignav.asked)


def test_connection_that_is_too_tight_is_dropped():
    # Arrives 12:20, plus ~45 min transfer, 45 min slack and 2 h at the airport.
    assert not search([bus(FRIDAY, "07:30", "12:20")], [flight(FRIDAY, "15:00", "16:30")]).trips


def test_ride_limit():
    rides, flights = [bus(FRIDAY, "07:30", "13:00")], [flight(FRIDAY, "20:00", "21:30")]
    assert not search(rides, flights, max_ride_hours=5).trips
    assert search(rides, flights, max_ride_hours=6).trips


def moving_hours(trip):
    """All legs, with 2 hours before each flight and 30 minutes after it."""
    return sum(x.duration.total_seconds() / 3600 + (2.5 if x.mode == "flight" else 0) for x in trip.legs)


def test_nights_in_layover_city():
    rides = [bus(MONDAY, "07:30", "12:20"), bus(MONDAY + timedelta(days=1), "07:30", "12:20")]
    flights = [flight(MONDAY + timedelta(days=2), "18:00", "19:30")]
    result = search(rides, flights, min_nights=1, max_nights=1)
    assert [t.nights for t in result.trips] == [1]
    (trip,) = result.trips
    # Only the time in the city isn't travel: getting to the airport and waiting there is.
    assert trip.travel_hours == pytest.approx(moving_hours(trip)) and trip.elapsed_hours > 30
    # Leaves for the airport on the day of the flight, not when the bus arrives.
    assert trip.legs[1].arrive == at(MONDAY + timedelta(days=2), "16:00")
    assert {t.nights for t in search(rides, flights, min_nights=1, max_nights=2).trips} == {1, 2}
    assert not search(rides, flights).trips


def test_a_night_between_the_flight_and_the_bus():
    onward = bus(FRIDAY, "09:00", "22:00")

    class FromBudapest(FakeFlix):
        def reachable(self, city):
            return [BUDAPEST] if city is BUCHAREST else []

        def rides(self, a, b, day, adults):
            return [onward] if (a, b, day) == (BUDAPEST, BUCHAREST, FRIDAY) else []

    there = flight(FRIDAY - timedelta(days=1), "18:00", "19:00", a="ZAG", b="BUD")
    q = Query("Zagreb", "Bucharest", MONDAY, MONDAY + timedelta(days=6), max_nights=1, max_ride_hours=14)
    (trip,) = Search(FromBudapest([]), FakeKiwi([there]), NoRyanair(), None).run(q).trips
    assert [x.mode for x in trip.legs] == ["transfer", "flight", "transfer", "bus"] and trip.nights == 1
    assert trip.travel_hours == pytest.approx(moving_hours(trip)) and trip.elapsed_hours > 24


AT_THE_AIRPORT = City("lis", "Budapest Airport", "HU", 47.433, 19.262, 235, 16, 100)


class ToTheAirport(FakeFlix):
    """Buses between Zagreb and Budapest stop only at its airport."""

    def __init__(self, rides, back=False, stops=(AT_THE_AIRPORT,)):
        super().__init__(rides)
        self.back, self.stops = back, list(stops)

    def find_city(self, name):
        return BUDAPEST if name == "Budapest" else super().find_city(name)

    def reachable(self, city):
        return self.stops if city is (BUCHAREST if self.back else ZAGREB) else []

    def rides(self, a, b, day, adults):
        stop, home = (a, b) if self.back else (b, a)
        return [r for r in self._rides if r.depart.date() == day and stop is AT_THE_AIRPORT
                and home is (BUCHAREST if self.back else ZAGREB)]


@pytest.mark.parametrize("stops", [(AT_THE_AIRPORT,), (AT_THE_AIRPORT, BUDAPEST)])
def test_a_night_after_a_bus_to_the_airport_takes_the_way_into_the_city_and_back(stops):
    q = Query("Zagreb", "Bucharest", MONDAY, MONDAY + timedelta(days=6), max_nights=1)
    rides = [bus(FRIDAY, "07:30", "12:20")]
    same_day, next_day = (flight(FRIDAY + timedelta(days=n), "18:00", "19:30") for n in (0, 1))
    found = {t.nights: t for t in Search(
        ToTheAirport(rides, stops=stops), FakeKiwi([same_day, next_day]), NoRyanair()).run(q).trips}
    assert [x.mode for x in found[0].legs] == ["bus", "transfer", "flight", "transfer"] and not found[0].legs[1].price
    ride, into, back, *_ = found[1].legs
    assert (into.origin, into.destination, back.origin, back.destination) == ("BUD", "Budapest", "Budapest", "BUD")
    assert into.depart == ride.arrive and back.arrive == at(FRIDAY + timedelta(days=1), "16:00")
    assert into.price == back.price > 0 and found[1].price == pytest.approx(found[0].price + 2 * into.price)
    assert found[1].travel_hours == pytest.approx(moving_hours(found[1]))


def test_a_night_before_a_bus_from_the_airport_takes_the_way_into_the_city_and_back():
    there = flight(FRIDAY - timedelta(days=1), "18:00", "19:00", a="ZAG", b="BUD")
    q = Query("Zagreb", "Bucharest", MONDAY, MONDAY + timedelta(days=6), max_nights=1, max_ride_hours=14)
    (trip,) = Search(ToTheAirport([bus(FRIDAY, "09:00", "22:00")], back=True), FakeKiwi([there]), NoRyanair()).run(q).trips
    assert [x.mode for x in trip.legs] == ["transfer", "flight", "transfer", "transfer", "bus"] and trip.nights == 1
    assert trip.legs[2].destination == trip.legs[3].origin == "Budapest"
    assert trip.legs[3].arrive == at(FRIDAY, "08:45")


def test_weekend_only():
    q = Query("a", "b", MONDAY, MONDAY + timedelta(days=13), weekend=True)
    assert allowed(trip(10, 5, at(FRIDAY, "16:30")), q)
    assert not allowed(trip(10, 5, at(FRIDAY, "15:30")), q)
    assert allowed(trip(10, 5, at(FRIDAY + timedelta(days=2), "09:00")), q)
    assert not allowed(trip(10, 5, at(FRIDAY + timedelta(days=2), "22:00")), q)
    assert not allowed(trip(10, 5, at(MONDAY, "09:00")), q)


def test_whole_trip_stays_inside_the_date_range():
    q = Query("a", "b", FRIDAY, FRIDAY)
    assert allowed(trip(10, 5), q)
    assert not allowed(trip(10, 20), q)


@pytest.mark.parametrize("start,end,nights", [
    ((0, "12:20"), (0, "18:00"), 0),
    ((0, "22:45"), (1, "06:00"), 1),
    ((0, "00:30"), (0, "09:00"), 1),
    ((0, "05:15"), (0, "14:00"), 0),
    ((0, "12:00"), (2, "12:00"), 2),
])
def test_nights_between(start, end, nights):
    a, b = (at(FRIDAY + timedelta(days=d), t) for d, t in (start, end))
    assert nights_between(a, b) == nights


def test_pareto_keeps_only_unbeaten_trips():
    cheap, fast, beaten = trip(20, 12), trip(50, 6), trip(55, 8)
    assert pareto([beaten, fast, cheap]) == [cheap, fast]


def test_overnight_trips_do_not_hide_same_day_ones():
    same_day, overnight = trip(58, 14), Trip(trip(53, 32).legs, "Vienna", 1, timedelta(hours=24))
    assert best_by_nights([overnight, same_day], 10, 8) == [same_day, overnight]


def test_a_night_too_short_to_sleep_counts_as_travel_time():
    legs = trip(20, 15).legs
    short, long = (Trip(legs, "Venice", 1, timedelta(minutes=m)) for m in (419, 420))
    assert (short.travel_hours, long.travel_hours) == (15, 8)
    assert pareto([short, long]) == [long]


def test_says_why_when_no_bus_fits():
    result = search([bus(FRIDAY, "07:30", "13:00")], [flight(FRIDAY, "20:00", "21:30")])
    assert not result.trips and "--max-ride" in result.notes[0]


def test_shortlist_does_not_let_one_city_take_every_slot():
    bud, vie = (Hub(airports()[i], ((City(i, i, "", 0, 0, 240, 15), 15),)) for i in ("BUD", "VIE"))
    away = (airports()["OTP"],)
    many = [Candidate((h.airport,), away, FRIDAY + timedelta(days=i), fare, h)
            for h, fare in ((bud, 20), (vie, 60)) for i in range(10)]
    groups = [c.group for c in shortlist(many, Query("a", "b", FRIDAY, FRIDAY, details=6))]
    assert groups.count(">BUD") == 2 and groups.count(">VIE") == 2


def test_does_not_pay_for_a_day_a_free_source_already_covers():
    hub, away = Hub(airports()["VIE"], ((City("v", "Vienna", "AT", 0, 0, 240, 15), 15),)), (airports()["OTP"],)
    free = Candidate((hub.airport,), away, FRIDAY, 29, hub, known=flight(FRIDAY, "10:00", "12:00"))
    paid = [Candidate((hub.airport,), away, FRIDAY + timedelta(days=i), 29, hub) for i in (0, 1)]
    chosen = shortlist([free, *paid], Query("a", "b", FRIDAY, FRIDAY))
    assert chosen == [free, paid[1]]


def test_months():
    assert _months(date(2026, 12, 24), date(2027, 2, 1)) == [date(2026, 12, 1), date(2027, 1, 1), date(2027, 2, 1)]


# --- Kiwi client ------------------------------------------------------------------------


def kiwi_with(answer):
    """`answer` maps the search arguments to (itineraries, error)."""
    import json
    seen = []

    def handler(request):
        seen.append(args := json.loads(request.content)["params"]["arguments"])
        found, error = answer(args, len(seen))
        data = {"result": {"structuredContent": {"itineraries": found, "error": error}}}
        return httpx.Response(200, text=f"event: message\ndata: {json.dumps(data)}\n\n")

    client = httpx.Client(transport=httpx.MockTransport(handler))
    return Kiwi(Http(Cache(":memory:"), client, pause=0)), seen


def itinerary(day, a="BUD", b="BBU", number="W63292"):
    return {"price": 21.0, "bookingUrl": "https://kiwi.com/u/x", "outbound": {
        "from": a, "to": b, "departureTime": f"{day}T10:10:00", "arrivalTime": f"{day}T12:30:00",
        "segments": [{"carrierName": "Wizz Air", "flightNumber": number}]}}


BUD, BBU = airports()["BUD"], airports()["BBU"]


def test_kiwi_flight_is_parsed_with_local_times():
    kiwi, seen = kiwi_with(lambda args, n: ([itinerary(FRIDAY)], None))
    (leg,) = kiwi.flights([BUD], [BBU], FRIDAY, FRIDAY, 1, [4, 5, 6])
    assert (leg.carrier, leg.number, leg.price) == ("Wizz Air", "W63292", 21)
    assert leg.duration == timedelta(minutes=80)  # Bucharest is an hour ahead
    assert seen[0]["fly_days"] == "5,6,0"


def test_kiwi_searches_busy_airports_separately_and_the_rest_together():
    def answer(args, n):
        first, last = (date(*map(int, reversed(args[k].split("/")))) for k in ("departureDate", "departureDateTo"))
        days = [first + timedelta(days=i) for i in range((last - first).days + 1)]
        busy = [a for a in args["flyFrom"].split(",") if a in ("BUD", "VIE")]
        found = [itinerary(d, a) for d in days for a in busy]
        return (found or [itinerary(FRIDAY, "SPU")] * ("SPU" in args["flyFrom"]))[:15], None

    kiwi, seen = kiwi_with(answer)
    hubs = [airports()[i] for i in ("LJU", "BUD", "SPU", "VIE")]
    legs = kiwi.flights(hubs, [BBU], MONDAY, MONDAY + timedelta(days=19), 1)
    assert [s["flyFrom"] for s in seen] == ["LJU,BUD,SPU,VIE", "BUD", "BUD", "VIE", "VIE", "LJU,SPU"]
    assert len([x for x in legs if x.origin == "BUD"]) == 20  # every day, though a page holds 15
    assert len([x for x in legs if x.origin == "SPU"]) == 1  # not hidden by the busy ones


def test_kiwi_splits_long_airport_lists():
    kiwi, seen = kiwi_with(lambda args, n: ([itinerary(FRIDAY)] if "BUD" in args["flyFrom"] else [], None))
    many = [a for a in airports().values() if a.iata != "BUD"][:29] + [BUD]
    assert len(kiwi.flights(many, [BBU], FRIDAY, FRIDAY, 1)) == 1
    assert [len(s["flyFrom"].split(",")) for s in seen] == [25, 5]


def test_kiwi_offering_an_airport_nobody_asked_for():
    """Asked for Venice, it answers with Treviso. The other airports still get their turn."""
    def answer(args, n):
        asked = args["flyFrom"].split(",")
        page = [itinerary(FRIDAY, "TSF", number=str(i)) for i in range(15)] if "VCE" in asked else []
        return page or [itinerary(FRIDAY, a) for a in asked], None

    kiwi, seen = kiwi_with(answer)
    some = [airports()[a] for a in ("VIE", "VCE", "BUD")]
    found = kiwi.flights(some, [BBU], FRIDAY, FRIDAY, 1)
    assert [s["flyFrom"] for s in seen] == ["VIE,VCE,BUD", "VCE", "VIE,BUD"]
    assert {leg.origin for leg in found} == {"TSF", "VIE", "BUD"}


def test_kiwi_retries_a_temporary_error():
    kiwi, seen = kiwi_with(lambda args, n: ([], "Something went wrong.") if n < 3 else ([itinerary(FRIDAY)], None))
    assert len(kiwi.flights([BUD], [BBU], FRIDAY, FRIDAY, 1)) == 1 and len(seen) == 3


def test_kiwi_failure_is_reported():
    kiwi, _ = kiwi_with(lambda args, n: ([], "Something went wrong."))
    with pytest.raises(SourceError, match="Something went wrong"):
        kiwi.flights([BUD], [BBU], FRIDAY, FRIDAY, 1)


# --- Ignav client, against the format in its documentation -------------------------------


def ignav_with(handler, **options):
    client = httpx.Client(transport=httpx.MockTransport(handler))
    return Ignav("key", Cache(":memory:"), client=client, **options)


def calendar_answer(request, fare=25, currency="EUR"):
    import json
    period = json.loads(request.content)["departure_date_range"]
    start, end = date.fromisoformat(period["start"]), date.fromisoformat(period["end"])
    price = fare and {"amount": fare, "currency": currency, "status": "unverified"}
    return httpx.Response(200, json={"dates": [
        {"departure_date": str(start + timedelta(days=i)), "price": price or None}
        for i in range((end - start).days + 1)]})


def test_calendar_month_costs_one_request_and_is_remembered():
    ignav = ignav_with(calendar_answer)
    assert len(ignav.calendar("BUD", "BUH", MONDAY, MONDAY + timedelta(days=3), 0)) == 4
    assert len(ignav.calendar("BUD", "BUH", MONDAY + timedelta(days=5), MONDAY + timedelta(days=30), 0)) == 26
    assert ignav.used == ignav.used_in_total == 1


def test_routes_without_flights_are_remembered_too():
    ignav = ignav_with(lambda r: calendar_answer(r, fare=None))
    for _ in range(3):
        assert ignav.calendar("RJK", "BUH", MONDAY, FRIDAY, 0) == {}
    assert ignav.used == 1


def test_budget_keeps_a_reserve_for_exact_times():
    ignav = ignav_with(calendar_answer, budget=2)
    ignav.calendar("BUD", "BUH", MONDAY, FRIDAY, 0, reserve=1)
    with pytest.raises(BudgetReached):
        ignav.calendar("VIE", "BUH", MONDAY, FRIDAY, 0, reserve=1)
    ignav.calendar("VIE", "BUH", MONDAY, FRIDAY, 0)


def test_failed_requests_are_not_counted():
    ignav = ignav_with(lambda r: httpx.Response(402, json={"error": {"code": "billing_required", "message": "Used up"}}))
    with pytest.raises(SourceError, match="billing_required"):
        ignav.calendar("BUD", "BUH", MONDAY, FRIDAY, 0)
    assert ignav.used == ignav.used_in_total == 0


def test_other_currencies_are_refused():
    with pytest.raises(SourceError, match="EUR"):
        ignav_with(lambda r: calendar_answer(r, currency="USD")).calendar("BUD", "BUH", MONDAY, FRIDAY, 0)


def test_exact_flight_is_parsed():
    segment = {"marketing_carrier_code": "W6", "marketing_carrier_name": "Wizz Air", "flight_number": "3001",
               "departure_airport": "BUD", "departure_time_utc": "2027-02-05T17:00:00Z",
               "departure_timezone": "Europe/Budapest", "arrival_airport": "BBU",
               "arrival_time_utc": "2027-02-05T18:30:00Z", "arrival_timezone": "Europe/Bucharest"}
    answer = {"itineraries": [{"price": {"amount": 30, "currency": "EUR", "status": "verified"},
                               "outbound": {"carrier": "Wizz Air", "segments": [segment]}}]}
    (leg,) = ignav_with(lambda r: httpx.Response(200, json=answer)).flights("BUD", "BUH", FRIDAY, 1, 0)
    assert (leg.number, leg.destination, leg.price, leg.changes) == ("W63001", "BBU", 30, 0)
    assert leg.depart.strftime("%H:%M") == "18:00" and leg.arrive.strftime("%H:%M") == "20:30"
