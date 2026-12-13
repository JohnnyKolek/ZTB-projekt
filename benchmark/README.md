# Runner ZTBD

Aplikacja Spring Boot obsługuje 24 scenariusze z PDF-a (C1–C6, R1–R6, U1–U6,
D1–D6) na PostgreSQL, MariaDB, MongoDB i Neo4j. Potrzebuje Javy 17+, Mavena,
Pythona 3.10+, Basha oraz działającego Docker Desktop z kontenerami Linux.

Runner wywołuje skrypty generowania, ładowania i zmiany indeksów. Ładowanie odtwarza
dane w kontenerach projektu ZTBD. Podczas serii nie uruchamiaj ręcznie poleceń,
które zmieniają te same kontenery lub zbiory.


## API

W pierwszym oknie PowerShella, z katalogu głównego:

```powershell
Push-Location benchmark
mvn spring-boot:run
```

W drugim oknie, również z katalogu głównego:

```powershell
$base = 'http://127.0.0.1:8080'
Invoke-RestMethod "$base/scenarios"
$request = Get-Content benchmark/example-run.json -Raw | ConvertFrom-Json
$request.indexes = @('full')
$request | Add-Member -NotePropertyName operationLimit -NotePropertyValue 2
$run = Invoke-RestMethod "$base/runs" -Method Post -ContentType 'application/json' -Body ($request | ConvertTo-Json)
Invoke-RestMethod "$base/runs/$($run.id)"
```

Ta konfiguracja sprawdza wszystkie scenariusze na czterech silnikach dla zbioru
100k i wariantu `full`. `operationLimit` ogranicza liczbę wywołań scenariusza
na rozgrzewkę i próbę. Rozmiary paczek C3, D4 i D6 pozostają zgodne z PDF-em.
Do właściwego pomiaru wyślij `benchmark/example-run.json` bez tego limitu.
Przykład obejmuje trzy warianty indeksów. Dostępne rozmiary to
`100k`, `500k`, `1m`, `5m` i `10m`.

`POST /runs` zwraca HTTP 202 z identyfikatorem i nagłówkiem `Location`.
Przez `GET /runs/{id}` widać aktualny etap, liczbę ukończonych kombinacji
i komunikat o błędzie. Kolejka obsługuje jedno zlecenie naraz. Po wznowieniu
usługi przerwane zlecenia otrzymują status `INTERRUPTED`.

## Uruchomienie jedną komendą z Git Bash

Jeśli Java, Maven, Python i Docker są dostępne w tym środowisku, z katalogu
głównego uruchom:

```bash
bash benchmark/run.sh
```

Skrypt domyślnie używa `benchmark/example-run.json`. Opcjonalnie przyjmuje
ścieżkę do innego pliku ze zleceniem.

## Uruchomienie z kontenera (zalecane na Windows z Docker Desktop)

Z Windows połączenia do baz idą przez przekierowane porty Docker Desktop. Tam
każde zapytanie większe niż ok. 900 B (np. długi potok MongoDB) albo paczka
`useBulkStmts` w MariaDB dostawało stałe ~40 ms opóźnienia TCP (Nagle/delayed
ACK), niezależnie od pracy serwera. Dlatego do pomiarów uruchamiaj runner
w kontenerze z `--network host`. Z Git Bash, z katalogu głównego:

```bash
bash benchmark/run-docker.sh results/runs/<zlecenie>.json
```

Skrypt buduje jar Mavenem na hoście i obraz `ztbd-runner` z
`benchmark/Dockerfile.runner` (Java 21 + docker CLI z compose). Potem uruchamia
runner z zamontowanym `/var/run/docker.sock` i repozytorium pod ścieżką Docker
Desktop (`/run/desktop/mnt/host/c/...`). Dzięki temu `scripts/*.sh` tworzą bazy
z tymi samymi bind mountami co przy starcie z Windows. Plik zlecenia musi leżeć
w repozytorium. Generator danych (Python) nie jest wtedy dostępny, więc zbiory
w `data/` trzeba wygenerować wcześniej na hoście (`bash scripts/generate.sh`).

## Pomiary i pliki

Każde zlecenie zapisuje pliki do `results/runs/<id>/`:

- `measurements.csv` z trzema próbami, wierszem `summary` ze średnią i odchyleniem
  standardowym ms/op oraz ewentualnymi przekroczeniami limitu lub błędami.
- `run.log` z postępem, wyjściem skryptów i informacjami diagnostycznymi.
- `metadata.json` z konfiguracją zlecenia, statusem i znacznikami czasu.
- `parameters.json` ze wspólnymi parametrami przygotowanymi deterministycznie
  z danych generatora przed uruchomieniem silników.

Warm-up, przygotowanie rekordów i odtworzenie danych są poza pomiarem. Zapis
obejmuje zatwierdzenie transakcji tam, gdzie operacja obejmuje wiele encji.
Limit próby wynosi 600 s. Na zbiorze 100k runner porównuje znormalizowane wyniki
odczytu. R5 w Neo4j jest wyłączony z porównania skrótów, ponieważ silnik
dopasowuje podciąg w tekście JSON. Neo4j przetwarza JSON jako tekst również
dla U3 i D6. R6 liczy zamówienie pasujące do produktu wejściowego raz, zgodnie
z zapytaniem MongoDB z PDF-a. U5 sumuje ilości danego produktu w zamówieniu.
Wykorzystanie wirtualnego indeksu koloru w pełnym wariancie MariaDB należy
potwierdzić przez EXPLAIN w etapie analizy planów.

## Opcjonalny wariant modelu Neo4j

Kolor można zapisać jako osobną właściwość `color` na węzłach `:Product`.
Import oraz scenariusze C4 i U3 powinny wtedy utrzymywać zgodność tej
właściwości z polem `color` w JSON-ie. Scenariusze R5 i D6 mogłyby filtrować
przez `p.color = $color` i korzystać z indeksu zakresowego na
`:Product(color)` w wariancie `full`. Po sprawdzeniu równoważności wyników
można włączyć R5 dla Neo4j do porównania sum kontrolnych. Wyniki pomiarów
dla tego wariantu warto oznaczyć w raporcie jako osobny model danych.
