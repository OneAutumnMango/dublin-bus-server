# Future work: make Luas / DART / rail stops distinguishable

Status: not started. Noted 2026-11-23. The user asked to be reminded until it is done or dropped.

## Problem
Arrival rows show a tram/train icon (`mode` on arrivals and routes), but stops themselves have no mode.
`StopResponse` lists only the routes serving a stop, so in stop search, favourites, widgets and map markers
a Luas stop or rail station looks like a bus stop (and names can collide, e.g. "Ranelagh" bus stops vs the
Luas stop). Rail stop ids: `8220GA...` (Luas, codes 998xxx), `8240IR...`/`8220IR...` (rail, codes 999xxx).
Both Luas platforms at one stop share a stop code.

## Likely design
- Server: derive `modes` per stop from the routes serving it (`stopRoutes` + `Route.mode`) and add it to
  `StopResponse` (omitted for bus-only stops so existing responses are unchanged).
- App: show the tram/train icon in search results, favourites, widget rows and on map markers.
- Decide how to present a stop served by more than one mode, and the shared Luas stop code.
