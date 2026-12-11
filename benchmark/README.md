# Runner ZTBD

Aplikacja Spring Boot obsługuje 24 scenariusze z PDF-a (C1–C6, R1–R6, U1–U6,
D1–D6) na PostgreSQL, MariaDB, MongoDB i Neo4j. Potrzebuje Javy 17+, Mavena,
Pythona 3.10+, Basha oraz działającego Docker Desktop z kontenerami Linux.

Runner wywołuje skrypty generowania, ładowania i zmiany indeksów. Ładowanie odtwarza
dane w kontenerach projektu ZTBD. Podczas serii nie uruchamiaj ręcznie poleceń,
które zmieniają te same kontenery lub zbiory.

## Windows z PowerShellem i Git Bash

Uruchom Docker Desktop. W PowerShellu przejdź do katalogu głównego projektu i
sprawdź dostępność narzędzi.

```powershell
java -version
mvn -version
python --version
docker compose version
docker info --format '{{.ServerVersion}}'
```

Jeśli Maven nie znajduje Javy, ustaw `JAVA_HOME` na katalog JDK. Przykład
dla JDK dostępnego na komputerze użytym do implementacji:

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\openjdk-23.0.1"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
```

Ustaw ścieżkę do Git Bash. Jeśli `python` wskazuje tylko skrót Microsoft Store,
ustaw też ścieżkę do działającego Pythona 3.10+. Możesz wykorzystać interpreter
dostarczony z tym środowiskiem Codex, jeśli ścieżka istnieje:

```powershell
$env:BENCHMARK_BASH = 'C:\Program Files\Git\bin\bash.exe'
$env:BENCHMARK_PYTHON = "$env:USERPROFILE\.cache\codex-runtimes\codex-primary-runtime\dependencies\python\python.exe"
```

Aby zmienić porty baz, skopiuj plik `infra/.env.example` do `infra/.env`
i edytuj go przed startem. Skrypty utworzą go same, jeśli plik jeszcze nie istnieje.
API nasłuchuje domyślnie na `127.0.0.1:8080`. Port można zmienić przez
`BENCHMARK_PORT`.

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
