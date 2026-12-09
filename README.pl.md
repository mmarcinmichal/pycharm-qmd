<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo-dark.svg">
    <img alt="QMD Editor" src="assets/logo-light.svg" width="360">
  </picture>
</p>

# QMD Editor – wtyczka do PyCharma

[![Build](https://github.com/mmarcinmichal/pycharm-qmd/actions/workflows/build.yml/badge.svg?branch=main&event=push)](https://github.com/mmarcinmichal/pycharm-qmd/actions/workflows/build.yml?query=branch%3Amain+event%3Apush)
[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/37173-qmd-editor?label=Marketplace)](https://plugins.jetbrains.com/plugin/37173-qmd-editor)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/37173-qmd-editor)](https://plugins.jetbrains.com/plugin/37173-qmd-editor)

**Interaktywne dokumenty obliczeniowe w PyCharmie.** Uruchamianie komórek Pythona w dokumentach Quarto (`.qmd`)
w stylu RStudio: klikasz ▶ przy komórce, a wynik pojawia się bezpośrednio pod nią w edytorze. Praca jak w notebooku,
a dokument pozostaje zwykłym plikiem Markdown, czytelnym w Git.

*English version: [README.md](README.md)*

## Funkcje

- **▶ w marginesie** przy każdej komórce ```` ```{python} ```` (uruchom komórkę) i ⏫ (uruchom wszystkie powyżej).
- **Wyniki inline** pod komórką: stdout, stderr, wartość ostatniego wyrażenia (`;` na końcu ją ukrywa),
  tracebacki z **prawdziwymi numerami linii pliku .qmd** i wykresy matplotlib. Każdy wynik ma przyciski „Copy”
  i „✕”, status, licznik wykonań `[n]` i czas trwania.
- **Trwała sesja Pythona na dokument**: zmienne żyją między komórkami, jak w notebooku.
- **Dwa silniki, wybierane automatycznie**:
  - **Jupyter (ipykernel)**: używany, gdy interpreter ma `ipykernel` i `jupyter_client`. Tak samo wykonuje kod
    Quarto. Daje pełne IPython: magie łącznie z `%%`, `clear_output`, bogate repr, poprawne przerywanie,
    wykresy retina.
  - **Wbudowany**: czysty Python 3.8+ bez dodatkowych pakietów. Jest automatycznym fallbackiem.
- **Run All i Run Above zatrzymują się na pierwszym błędzie**, jak `quarto render`. Kolejne komórki dostają status
  „skipped”. *Interrupt* anuluje też komórki czekające w kolejce.
- **Tabele pandas** są rysowane natywnie: wyrównane liczby, paski wierszy, `⋮` przy przycięciu (według opcji
  pandas `display.max_rows`/`min_rows`) oraz rozmiar `N rows × M columns`. „Copy” kopiuje tabelę jako TSV.
- **Interaktywne wykresy Plotly** i każdy wynik HTML (np. pandas Styler) w osadzonej przeglądarce (JCEF) pod
  komórką. plotly.js zawsze pochodzi z pakietu `plotly` w Twoim interpreterze, **nigdy z internetu**.
  `fig.show()` działa w obu silnikach, a w ciemnym motywie IDE wykresy dostają szablon `plotly_dark`.
  „Open ↗” otwiera wynik w zwykłej przeglądarce.
- **Wyrażenia inline** w tekście mają tę samą składnię co w Quarto, więc `quarto render` wstawi te same wartości:

  ```markdown
  Obliczony wynik dla miasta **`{python} miasto`** to `{python} wynik`. Brutto: `{python} round(wynik * 1.23, 2)`.
  ```

  Po uruchomieniu komórek każde wyrażenie jest obliczane w tej samej sesji, a wynik pojawia się tuż za nim
  (`⇒ Warszawa`), błąd na czerwono. Edycja wyrażenia chowa jego nieaktualną wartość. Akcja
  *Evaluate Inline Expressions* przelicza wyrażenia bez uruchamiania komórek. Wyrażenie musi być w backtickach.
- **Quarto Preview** (Ctrl+Shift+K) uruchamia `quarto preview` z podglądem w karcie IDE, który odświeża się po
  każdym zapisie. **Quarto Render** uruchamia `quarto render` i otwiera wynik: HTML w IDE, PDF/DOCX w aplikacji
  systemowej. `QUARTO_PYTHON` wskazuje interpreter, w którym działają komórki.
- Działają `display()`, `input()` (okno dialogowe), `!polecenie`, `%pip install …`, `%cd`, `%time` i paski postępu
  ze znakiem `\r`.
- `#| eval: false` jest pomijane przez Run All i Run Above (kliknięcie ▶ uruchamia komórkę mimo tego).
- Podświetlanie i podpowiedzi Pythona wewnątrz bloków `{python}`. `.qmd` otwiera się jako Markdown, więc działa
  też podgląd.

## Skróty (jak w RStudio)

| Akcja                         | Windows/Linux       | macOS              |
|-------------------------------|---------------------|--------------------|
| Uruchom komórkę               | Ctrl+Shift+Enter    | Cmd+Shift+Enter    |
| Uruchom zaznaczenie / linię   | Ctrl+Enter          | Cmd+Enter          |
| Uruchom wszystkie             | Ctrl+Alt+R          | Cmd+Alt+R          |
| Uruchom wszystkie powyżej     | Ctrl+Alt+P          | Cmd+Alt+P          |
| Quarto Preview                | Ctrl+Shift+K        | Cmd+Shift+K        |

Skróty mają pierwszeństwo tylko w plikach `.qmd`. Gdy kursor jest poza komórką, Ctrl+Enter i Ctrl+Shift+Enter
działają normalnie. Wszystkie akcje są też w menu kontekstowym edytora i w *Tools → QMD Editor*.

## Ustawienia

*Settings → Tools → QMD Editor* (także link *Settings* na pasku nad edytorem). Zapisywane per użytkownik
w konfiguracji IDE, nigdy w projekcie:

- **Silnik**: automatyczny, Jupyter albo wbudowany.
- **Interpreter**: puste pole oznacza interpreter projektu (*Settings → Python Interpreter*).
- **Zatrzymuj sesję Pythona po zamknięciu dokumentu** (domyślnie włączone): zwalnia pamięć zajętą przez duże dane
  lub modele.
- **Quarto CLI**: puste pole oznacza automatyczne wykrywanie (`PATH`, `QUARTO_PATH`, domyślne katalogi instalacji,
  także kopie dołączone do RStudio i Positron).

## Cykl życia sesji

- Jedna sesja na dokument. Startuje przy pierwszym uruchomieniu, poza wątkiem UI, a wyniki od razu pokazują się
  jako „queued”.
- **Zmiana nazwy lub przeniesienie** dokumentu zachowuje sesję.
- **Zmiana interpretera** (projektu albo w ustawieniach) nie zabija działającej sesji. Pasek pokazuje ostrzeżenie,
  a powiadomienie proponuje *Restart Python*.
- Sesja kończy się po *Restart*/*Stop*, zamknięciu projektu albo zamknięciu dokumentu (konfigurowalne).

## Bezpieczeństwo

- **Kod działa tylko w zaufanych projektach.** W projekcie otwartym w trybie Safe Mode uruchamianie komórek oraz
  Quarto Render/Preview są blokowane, dopóki nie zaufasz projektowi.
- Kod uruchamia się wyłącznie na Twoje polecenie (▶, skrót, pasek), nigdy przy samym otwarciu dokumentu.
- Wyniki HTML i Plotly pochodzą z Twojego kodu. Osadzona przeglądarka może pokazać tylko własną stronę wyniku:
  linki i okna popup otwierają się w zwykłej przeglądarce. To ogranicza nawigację, ale nie jest piaskownicą dla
  niezaufanego HTML/JavaScript, więc traktuj wyniki jak kod, który je wygenerował.
- plotly.js pochodzi z pakietu `plotly` w Twoim interpreterze, nigdy z internetu.

## Wymagania

| Co                                    | Wymagane?   | Do czego                                                     |
|---------------------------------------|-------------|--------------------------------------------------------------|
| PyCharm 2026.3.x                      | tak         | zob. [Kompatybilność](#kompatybilność)                        |
| Python 3.8+                           | tak         | interpreter, w którym działają komórki                       |
| `ipykernel`, `jupyter_client`         | opcjonalnie | silnik Jupyter. Bez nich działa silnik wbudowany              |
| `matplotlib`, `pandas`, `plotly`      | opcjonalnie | wykresy, tabele, interaktywne wykresy, tylko jeśli ich używasz |
| [Quarto CLI](https://quarto.org/docs/get-started/) 1.4+ | opcjonalnie | Render/Preview                          |

## Instalacja

1. *Settings → Plugins → Marketplace*, wyszukaj **QMD Editor** i kliknij *Install*
   ([strona wtyczki](https://plugins.jetbrains.com/plugin/37173-qmd-editor)). Aktualizacje przychodzą przez IDE.
2. Alternatywnie pobierz podpisany ZIP z [najnowszego wydania](https://github.com/mmarcinmichal/pycharm-qmd/releases)
   (albo artefakt `plugin-zip` z [przebiegu CI](https://github.com/mmarcinmichal/pycharm-qmd/actions)) lub zbuduj go
   sam, a potem *Settings → Plugins → ⚙ → Install Plugin from Disk…* i wskaż ZIP.
3. Zrestartuj PyCharma i otwórz `samples/demo-1.qmd` (funkcje interaktywne, także celowe błędy) albo
   `samples/demo-2.qmd` (dokument bez błędów, który renderuje się też w Quarto).

## Kompatybilność

| PyCharm            | Build | Status                                      |
|--------------------|-------|---------------------------------------------|
| 2026.3 – 2026.3.x  | 263.* | wspierany, sprawdzany przez Plugin Verifier |

Wtyczka jest kompilowana przeciwko najniższej wspieranej wersji (2026.3). Przy każdym pushu Plugin Verifier
sprawdza zgodność binarną z obiema granicami zakresu. Zakres nie jest otwarty w górę. Testy działają na Linux,
Windows i macOS.

## Budowanie i rozwój

Wystarczy Git i dowolna Java 17+. Build sam pobiera PyCharma 2026.3, a gdy w systemie nie ma JDK 25, także JDK 25.

```shell
./gradlew buildPlugin   # -> build/distributions/*.zip
./gradlew test          # testy headless, w tym prawdziwe wykonanie komórek w obu silnikach
./gradlew verifyPlugin  # Plugin Verifier
./gradlew runIde        # PyCharm w piaskownicy z wtyczką
```

Testy kernela wymagają Pythona 3 w `PATH` z grupą zależności `test` z `pyproject.toml`
(`pip install --group test`, pip >= 25.1, albo `uv pip install --group test`). `pyproject.toml` zawiera wyłącznie
grupy zależności (PEP 735), bo repozytorium to wtyczka, a nie pakiet Pythona. Te same listy (`jupyter`,
`rich-outputs`) opisują opcjonalne pakiety dla użytkowników. Lokalne ustawienia (zainstalowany
PyCharm `pycharmPath=…`, JDK 25 `org.gradle.java.installations.paths=…`) trzymaj w `~/.gradle/gradle.properties`,
nigdy w repozytorium.

**Wydanie:** podbij `pluginVersion`, uzupełnij `CHANGELOG.md` i wypchnij tag `v<pluginVersion>`. Workflow
`release.yml` zbuduje, zweryfikuje i podpisze wtyczkę, wyśle ją do JetBrains Marketplace i dołączy ZIP do GitHub
Release. Jednorazową konfigurację podpisu i Marketplace opisuje [RELEASING.md](RELEASING.md).

## Ograniczenia

- Wykonywane są tylko komórki Pythona. `{r}`, `{bash}` itd. są podświetlane, ale nie uruchamiane.
- Wyniki żyją w IDE do zamknięcia projektu i nie są zapisywane w dokumencie.
- Silnik wbudowany na Windows nie przerwie blokującego wywołania C (np. `time.sleep`). Silnik Jupyter przerywa
  poprawnie.
- Bardzo szerokie tabele są przycinane do szerokości edytora (pełne dane daje „Copy”). ipywidgets nie są obsługiwane.
- Magie komórkowe `%%…` działają tylko w silniku Jupyter.

## Cytowanie

Jeśli używasz QMD Editor w pracy naukowej, zacytuj go: zob. [CITATION.cff](CITATION.cff) albo przycisk
*Cite this repository* na stronie repozytorium w GitHubie.
