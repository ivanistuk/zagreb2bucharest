# ZaBu

Short for Zagreb and Bucharest, but it works between other cities too.

Finds cheap one-way trips that combine a bus or train with a flight from another city,
such as Zagreb → Budapest by bus, then Budapest → Bucharest by plane.

There are two versions: an Android app in [android/](android/), and a simpler command-line
tool. Trains, cabin bag prices, taxis at night, the extra cities, the longer ways,
separate flight tickets, nights between flights, tight trips, UK travel permits, seats left, saved trips, price messages, closer searches of each weekend, real fares to and from airports, faraway airports and stations,
Ryanair's own price for every one of its flights and Wizz Air's likely own prices are only in the app.
Neither needs a server, an account or a key.

This is a hobby project for personal, non-commercial use. It isn't connected to FlixBus, Kiwi, Ryanair,
Wizz Air, Transitous or HŽPP.

## Android app

Works on Android 8 and newer. The phone asks FlixBus, Kiwi, Ryanair and Transitous directly.

**Install:** open the [latest release](https://github.com/ivanistuk/zagreb2bucharest/releases/latest) on the phone, download
the `.apk` file, open it and allow installing from that source.

**Updates:** when you open the app, it asks GitHub whether there's a newer release. If so, the first screen shows what's new,
and "Update" downloads it and hands it to Android. The first time, Android wants you to allow ZaBu to install apps, and it always
asks before it installs. Your settings and saved trips stay. Without a connection to GitHub, the app works as usual.

Google plans to restrict apps from unregistered developers worldwide in 2027, and that includes their updates. Installing over USB
(`adb install`) stays possible, and there's a one-time "advanced flow" on the phone or a free account for
up to 50 devices. See [Google's guide](https://developer.android.com/developer-verification/guides).

**Wizz Air's prices** are a guess, because only Kiwi's are known. Kiwi asks about 9% more than the airline: for Ryanair, whose own fares
are known, that was so on 150 flights in December 2026, as long as there were enough seats. Without that part, most Wizz Air prices are
typical fares such as €19.99 or €29.99. So the app takes it off, writes "about" and names Kiwi's price below. The share stands in
`android/engine/src/main/kotlin/layover/Model.kt` (`KIWI_FEE`) and needs updating by hand. With a cabin bag, Kiwi's price stays.

**Wizz Discount Club** (Standard) takes €10 off non-stop Wizz Air fares from €29.99, for up to two people. You only
get that price on wizzair.com while signed in, not on Kiwi. Check the fare there first, because Wizz Air decides on its own
fare whether the discount applies.

**Ryanair's prices** come from its own fare finder, not from Kiwi. It lists the cheapest flight of each day, and the app
asks for the price of any other one that Kiwi names. The fare is for one adult, so if there's only one seat left at that
price, two people pay more than the price in the list. The trip's screen then says so.

**Seats left:** the app says "Only 2 seats left at this price" when there are few, and for flights about how much more the next ones
cost. FlixBus sends that number itself. For flights, the app finds it out for the first three trips of each group in the list once the search
is done, when you open a trip and when it checks a saved one: it asks Kiwi for four more people than you are, and if they'd pay more
per person, for the numbers in between. That takes a few seconds, or longer right after a search, because Kiwi refuses some questions when there are more
than about 40 in a minute. No number means that there are enough seats, that Kiwi didn't answer, or that its price is too far from the one you see.

**Trains** have real times, but most have no price, so the app guesses one from the distance and writes "about". For fast trains in,
to and from Germany, the guess is higher shortly before the ride and for Fridays and Sundays, and lower for tickets bought months ahead. That's from a
[report](https://www.vzbv.de/sites/default/files/2026-08/26-07-28_DB-Preismonitoring_Chartbericht_V2.pdf) by German consumer advocates
on what the cheapest tickets between the five biggest cities cost from June 2024 to April 2026. The numbers stand in
`android/engine/src/main/kotlin/layover/Trains.kt` and need updating by hand.

Swiss trains cost far more for their distance, about €65 per person from Basel to Interlaken, and mostly the same every day. So within Switzerland
the guess is close to the normal fare, fitted to seven that travel sites named in 2026. Some trains have a few cheaper tickets, at up to
[half off](https://www.seat61.com/Swiss-trains.htm). Through trains from abroad are guessed as before, because they do have cheap tickets.

From Zagreb to Ljubljana, Maribor, Graz, Villach, Salzburg, Vienna, Munich (by day) and Budapest, and from
Rijeka to Ljubljana, it uses the fares that the Croatian railway [publishes](https://hzpp.hr/en/international/europe-by-train).
They count only for the trains listed there, mostly the direct ones, and are sold at the railway's international ticket
offices. Those to Austria and Germany have to be bought a day or, for the lower price, three days ahead, and are limited.
The fares are part of the app, so they need updating by hand: compare the table in
`android/engine/src/main/kotlin/layover/Hzpp.kt` with the railway's pages, then change the dates in it. For trips after
11 December 2027, when the timetable changes, the app writes "about" with these fares too, until someone updates them.

Night trains may take longer than your longest ride. Trains often show up last in a search, because
Transitous, a volunteer project, answers slowly when asked a lot. The app looks for trains on at most 20 routes and days per
trip search, and assumes that trains run alike on all workdays and on both weekend days.

**Expected trains:** Transitous has timetables for about 11 weeks ahead (as of December 2026), but cheap flights are often sold earlier. For
later dates the app shows the trains of the same weekday in the last week with a timetable, and says that they aren't confirmed yet. It takes
the trains of a Sunday for holidays that most countries share. That works well as long as the yearly timetable stays the same: in the French
railway's data, 335 of 340 trains on five routes ran the same way on Wednesdays from a week to three months later. For dates after the
change in December, the app shows no trains and says when to search again.

Some countries' timetables end weeks before the others, such as those of Spain, Greece, Bulgaria and Lithuania in January 2027. So the app
looks at how many trains of each company leave your start and your destination each day. Where the companies that run at least half of them
have no timetable from some day on, trains after it are only expected, too.

Trains count from and to the cities of 211 big airports, also where FlixBus doesn't go, as from Basel to Interlaken. Those cities are in
`android/engine/src/main/resources/layover/airport_cities.csv`.

If the start or the destination has no station within about 5 km, the app takes the nearest one within about 20 km that a road
leads to, such as Pontorson for Le Mont Saint-Michel. It adds the way between the two to the trip, with a time and a price guessed
from the distance. It doesn't know whether a bus runs there, so look for one, or for a taxi, before you book.

**Small places:** you can start from or go to any town, village or island, such as Hallstatt, Amalfi or Riquewihr. If FlixBus and the app's
own list have no city with just that name, the app asks Transitous for places. To and from these, it also uses local buses, trams
and ferries, as far as Transitous knows them, even if trains are off. Where it knows none, for example late in the evening, the last part
is by taxi from a station or an airport, with a time by road and a guessed price, and the app says so. Transitous lacks some local companies, such as the
buses of the Amalfi coast and the ferries to Hvar. There may be a ride after all, so look for one before you book.
If there's no road either, the app finds no trips and suggests a bigger town nearby.
Ferry prices are a guess too, fitted to the cheapest fares of six routes in Greece and Italy in 2026. The app leaves at least 20 minutes to board a ferry that sails for half an hour or more.

**No night travel** leaves out trips that are on the move between 1:00 and 5:00 local time: buses, trains,
flights and the way to or from an airport. Staying overnight in a city on the way is still fine.

**Longer ways:** after showing the first trips, the app also tries rides at both ends of a flight, such as
Zagreb → Budapest → Lisbon → Coimbra, and flights with a change from or to another city. If it has
plenty of trips by then, it only tries the longer ways most likely to be cheaper or quicker.

**Separate flight tickets:** for flights with a change, Kiwi adds a fee of about €20 per person (seen in December
2026). The app adds up the single fares instead, shows Kiwi's price next to them and links to both. It takes Ryanair's
own fares, and for the few trips with other airlines where it matters, Kiwi's price for each single flight. It only
does this if there's enough time to change: 15 minutes more than you want to be at the airport before a
flight, so usually 2 h 15 min, and 30 minutes more in the UK for passport control. If the second flight leaves from
another airport, the way there and 45 minutes in case it takes longer come on top. You collect your bags and check in again. If you miss the second flight, you pay for a
new one yourself. Kiwi's price can include its Connection Protection, which helps then: both bookings opened in December
2026 had it, but Kiwi's terms only promise it for some.

**Google Flights:** only Kiwi's price is known for airlines other than Ryanair and Wizz Air, and the airline itself is often cheaper. For
two people from Zagreb to Bucharest on 8 January 2027, Kiwi asked €495 for KLM and Google Flights showed €386. It was €291 and €272 for
Air Serbia, but €564 and €598 for Croatia Airlines with Austrian. So these flights have a second button, which opens Google Flights with
the airports, the day and the number of adults filled in. The app's own prices stay Kiwi's.

**Short changes:** if there are less than 2 hours between two flights, the list says how long and where before you open the trip.

**Through the UK:** to change planes there, EU citizens need a passport and a [travel permit (ETA)](https://www.gov.uk/eta). It
costs £20 each and is valid for two years. If a trip only passes through the UK, the app adds about €24 per person to its price,
says so, and links to the official page. If you have a permit already, the trip costs you that much less. Nothing is added for a change at
Heathrow or Manchester in one booking, because you can stay on this side of passport control there. The rules, the fee and the exchange rate are from
December 2026, stand in `android/engine/src/main/kotlin/layover/Uk.kt` and need updating by hand.

**Nights between two flights:** if you allow nights on the way, the app also tries one or more in the city between two
flights that are booked one by one. One of them is Ryanair's, the other can be of any airline, such as Zagreb → Memmingen
with Ryanair and on to Bucharest with Wizz Air the next day. With a cabin bag, the app doesn't look for these.

If a bus or train stops at the airport and there's a night until the flight, or between a flight and a bus from the airport, the app
counts the way into the city and back.

**Short nights:** the time in a city overnight isn't counted as travel time if it's 7 hours or more. A shorter one is, because it's
hardly enough to sleep, and the trip says "Only 5 h 15 min in Venice". So a trip like that only comes first if it's worth it.

**Options:** nights, the longest ride, the time at the airport, trains, people and discounts are behind one line on the first screen,
which says what they're set to. Tap it to change them. When you choose a city, those of your recent searches are listed first.
A recent search only names its dates and what else is different from the options now.

**Places to stay:** lodging is never in the price. For every night on the way, a trip has a button that opens Booking.com,
in its app if you have it, with the city, the dates and the number of people filled in.

**Time at the airport** before a flight is 2 hours, unless you choose another time from 1 to 3 hours. After a bus or
train, the app adds 45 minutes in case it's late, and 30 more if the train is only expected.

**Tight trips** leave less time than that: at least 1 hour to change between two flights at the same airport, or up to
30 minutes less before a flight, but never less than 1 hour. The app lists the best three of them separately, and only
if they're clearly cheaper (more than €5) than every other trip with as many nights, or clearly better for what an hour
is worth to you. Each one says where the time is short. For a quick change, take hand luggage only and have the next
boarding pass ready.

**Each weekend:** above the trips, the app shows the lowest price of each weekend, or of each week if the search isn't
only about weekends. Tap one to see only its trips. If a price has changed since you last did the same search, the old one stands below it for a day.

**Closer searches:** once the first results are there, the app searches each weekend or week alone, one after the other,
and asks Kiwi about each of its days if there are many flights. That often finds better trips, because Kiwi only lists
15 flights per search. It takes about a minute for each week, and a line above the trips says which one it's at. You can use the results in the meantime. If you tap a weekend, it's
next. With more than eight, the app does this for the eight with the lowest prices, and for any other one that you tap.
Leaving the app can stop these searches.

**All** lists every flight once, with the bus or train that's best for what an hour is worth to you. The best trips have a picture,
and the others stand below them in short rows. The button next to it, such as "€7 an hour", changes that amount. If other buses or trains fit the
same flight, the trip's screen lists them.

**Saved trips:** the bookmark on a trip's screen saves it to the top of the first screen. When you open the app, it checks
the saved trips whose prices are more than an hour old, which takes a few seconds for each. It then says what a trip cost when you
saved it, or which ride or flight isn't for sale any more. "Check now" checks all of them. Guessed train prices stay as they
are. Only the next trip has a picture, the others are short rows. A trip leaves the list a day after it's over.

**Other trips:** a saved trip's screen has a button that shows what else there is in the same weekend or week, for as many people. It does the search again that
found the trip. For trips saved before version 1.34, it takes a recent search on the same route, or else looks up the cities and uses the options that are set
now. In all results, a bookmark marks the trips you've saved, and those you've saved with another bus or train to the same flight.

**How a price has moved:** once the price of a saved trip has changed, a small line shows it, and the trip's screen says when it was lowest and
highest. Of each day on which it checked, the app
keeps the lowest, the highest and the last price. Days without a check are missing.

**Moved buses and flights:** if the bus or a flight of a saved trip has a new time, the app says so and shows the trip with that time. It also says
if you'd probably miss what comes next, because less than an hour is left for a flight or less than 15 minutes for a bus or train. It finds a flight by its number,
as long as it's still on the same day, and a bus by the ID that FlixBus gives each ride. If that ID is gone and no other bus leaves the
same stop at the same time, the app says that the bus isn't for sale any more. New times of trains aren't noticed, except
those that an expected train gets once its timetable is out. The app then says so, or that the train isn't in the timetable.

**Price messages for a trip:** "Tell me about changes" below the journey of a saved trip turns on notifications for that trip. The phone
then checks it about once a day, also while the app is closed, and tells you if the price is at least €5 higher or lower than
when you last saw it, if there are only a few seats left at that price, or if a bus or flight is moved or isn't for sale any more.

**Price messages for a search:** the bell at the top of the results does the same for a whole search. The phone repeats it about once a
day and tells you which weekends or weeks are at least €5 cheaper than when you last looked, whatever trip that is. With more than eight,
it only searches the eight with the lowest prices closely. Tap the message to open the search. A search with a bell comes first under
"Recent searches" and stays there until you turn the bell off or its last day is over. Each time takes about as long as doing the search yourself and
asks the sites as much, so keep it to one or two. It doesn't run while the app is on screen.

**When messages come:** from 22:00 to 8:00, they make no sound. Android decides when
the check runs. It can be late or left out, especially with a low battery or on phones that limit apps in the background, so
don't rely on it for a price you'd hate to miss. If the app was closed for more than 12 hours without a check, it says so below "Tell me about
changes", with a button to exempt it from battery saving. If you force-stop the app, the checks go on once you open it again.

**Age of the prices:** the app shows prices again for up to 6 hours without asking the sites, and says when they were checked.
"Refresh" checks all of them again, or only those of a weekend if you've opened one. If a site doesn't answer, the
older price stays and the app says so.

**Booking:** the buttons on a trip's screen open the site to book on. For most trains, that's only the railway's start page. Wizz Air's and Ryanair's open their own app instead, if
it's installed. In Ryanair's app, the search is filled in and "Let's go" shows the flight. That kind of link isn't documented, so
an update of Ryanair's app can break it.

**Share** on a trip's screen sends its times, prices and booking links as a message.

**To and from airports:** for 36 airports, such as Zagreb, Budapest, Vienna and Bucharest, the app has the real fare of a
usual bus or train to the city. For Zagreb, that's a ticket for city bus 290, not the quicker airport shuttle for about €8. The fares are in
`android/engine/src/main/resources/layover/airport_fares.csv`, with where each one was seen: 16 on the
site of the operator, the airport or the city, most others in travel guides. For Paris, it's the price planned for 2027. They were checked in
December 2026, with other currencies converted at the rates of 28 December, and need updating by hand about once a year. For all other airports, the app guesses the price from the distance.

**From one airport to another:** some trips land at one airport of a city and go on from another, such as Milan Bergamo and
Malpensa. No airline's price includes the way between them, so the app adds it to the price of the trip and says so.
For eight pairs of airports, it knows what the cheapest usual way costs and how long it takes. Those are in `airport_rides.csv` in the same folder, checked in December 2026.
Most of the times are rounded up, as websites don't agree on them. For any other airports, it guesses both from the distance.

Travel times are guessed from the distance too, except for 15 airports, such as Milan Malpensa, London Gatwick and
Bratislava. Of about 50 airports compared with real timetables in December 2026, those are the ones where the guess was
at least 10 minutes off. Their times are in `airport_times.csv` in the same folder, and include the usual wait for a bus or train.

**Faraway airports:** a bus or train and a flight are only joined if the airport is within 65 km of the stop. Seven airports are farther
from a big city, but have a direct bus there: Beauvais for Paris, Girona for Barcelona, Memmingen for Munich, Hahn for Frankfurt,
Skavsta for Stockholm, Pisa for Florence and Katowice for Kraków. The app knows what those buses cost and how long they take. That's in
`far_airports.csv` in the same folder, from websites checked in December 2026, some of them travel guides or ticket shops. The time for
Beauvais includes the metro across Paris. This is only for cities on the way: if you start in Paris or go there, FlixBus has a bus to Beauvais.

**Airports at night:** from midnight to 4:30, most airports have no bus or train to the city. The app then counts a taxi,
with a price it guesses from the distance and marks with "about". It knows 20 airports with a bus or train all night, such
as Budapest, Vienna and Bucharest. They're listed in `android/engine/src/main/kotlin/layover/Geo.kt`, were last checked in
December 2026 and need updating by hand. Elsewhere there may be a night bus too.

**Cabin bag** adds one for each adult to the flight prices. They come from Kiwi, so Ryanair's own fares, which never
include a bag, are left out of these searches. Kiwi doesn't say how much of a price is the bag, so the app can't
tell whether a Wizz Air fare qualifies for the club discount and doesn't take it off. FlixBus includes hand luggage.

**Extra cities:** FlixBus's city search doesn't find 173 places near an airport, such as Malta, Tenerife, Crete,
Trondheim and Marrakesh, so the app has its own list of them in `android/engine/src/main/resources/layover/cities.csv`.
It knows no buses there, only flights and direct trains.

**Contact for trains:** Transitous requires each app to say how its author can be reached. The app sends the
address after `contact=` in `android/gradle.properties` with every train search. It's set to this repository.
If you build your own version, put your own web address there. Left empty, the app is built without trains.
If it's a repository on GitHub, that's also where the app looks for updates.

**Build:** needs JDK 21 and the Android SDK. For a signed release, create your own key and
`android/keystore.properties` first.

```sh
cd android
export JAVA_HOME=~/.jdks/temurin-21 ANDROID_HOME=~/Android/Sdk
./gradlew :engine:test :app:testDebugUnitTest :app:assembleRelease
LIVE=1 CONTACT=<your address> ./gradlew :engine:test --tests '*LiveTest*' --rerun   # one real search
```

**Release:** raise `versionCode` and `versionName` in `android/app/build.gradle.kts`, commit that as "Raise the version to …",
push it and run `android/release.sh`. It runs the tests, builds the signed app and publishes it on GitHub, with the titles of the
commits since the version before as what's new. It needs GitHub's tool `gh`, logged in once with `gh auth login`. The signing key
stays on your computer. A debug build doesn't look for updates, because it's signed with another key.

**Back up `android/layover.jks` and `android/keystore.properties` somewhere private.** Android accepts an
update only if it's signed with the same key. Without the key you'd have to uninstall the app first,
which deletes its settings. Both files are ignored by Git.

`engine/` holds the search and runs without Android. `app/` holds the screens.

## Command line

Run `uv sync` once, then:

```sh
.venv/bin/layover search Zagreb Bucharest 2027-02-01 2027-02-28
.venv/bin/layover search Zagreb Bucharest 2027-02-01 2027-02-28 --weekend --adults 2
.venv/bin/layover search Zagreb Bucharest 2027-02-01 2027-02-28 --nights 1-2 --max-ride 5.5
```

- `--max-ride` is the longest bus ride in hours (default 5).
- `--nights` is how long to stay in the layover city. The time in the city isn't counted as travel time if it's 7 hours or more, but getting to and from its airport is. Lodging isn't included in the price.
- `--weekend` allows only trips from Friday 16:00 to Sunday (`--friday-from` changes the time).
- `--hour-value` is what an hour is worth to you in EUR. It only affects the order.
- `--json` prints the result for other programs.
- `layover search --help` lists the rest.

## Where the data comes from

| Source | Used for | Cost |
|---|---|---|
| [Kiwi.com's public search server](https://www.kiwi.com/pages/mcp/) | Flights from all airlines | Free, no key |
| Ryanair | Its own fares, sometimes a little cheaper than on Kiwi, and much cheaper with a change | Free |
| FlixBus | Buses and reachable cities | Free |
| [Transitous](https://transitous.org) | Train times, and local buses and ferries for small places, only in the app | Free, for open-source and non-commercial apps |
| [Ignav](https://ignav.com) | Optional second opinion or backup, only with `--ignav` | 1,000 free requests, once |

Kiwi refuses searches that come too quickly, so the tool uses about 10 per trip search and
remembers answers for 6 hours. To use Ignav, put `IGNAV_API_KEY=...` in `.env` (Git ignores it).
A search never uses more than `--max-requests` (default 30).

## Know before you book

- The tickets are separate. If the bus is late and you miss the flight, no one refunds you. The
  tool leaves 45 minutes of slack plus 2 hours at the airport (`--delay-minutes`, `--airport-minutes`).
- Prices marked `~` (airport transfers) are estimates from distance. Bags aren't included.
- On busy routes, only the cheapest flights are compared, not every departure.
- Flights "with a change" may be separate tickets too, also in one booking on Kiwi. Kiwi only helps with a missed one if the booking has its Connection Protection.
- None of the free sources comes with a promise. FlixBus and Ryanair are read through undocumented
  endpoints, and Kiwi's server is meant for AI assistants. Any of them can change or stop, and this
  is for personal, non-commercial use only.

## Development

`uv run pytest` runs the tests of the command-line tool. The app's tests are under Build above. Apart from
the live test, they don't use the network.

## Licence and credits

The code is under the [MIT licence](LICENSE). That doesn't cover the data that the sites return.

- Train, bus and ferry times and small places: [Transitous and its sources](https://transitous.org/sources/), including
  [OpenStreetMap](https://www.openstreetmap.org/copyright).
- Airports: [OurAirports](https://ourairports.com/data/) (public domain), with some cities renamed.
- Extra cities and the cities of big airports: [GeoNames](https://www.geonames.org/) ([CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)), with some names changed.
- Icons: Google's Material icons (Apache License 2.0).
- Typeface: [Urbanist](https://github.com/coreyhu/Urbanist) by The Urbanist Project Authors ([SIL Open Font License](android/app/urbanist-license.txt)).
