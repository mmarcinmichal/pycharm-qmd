# Quarto QMD Runner – wtyczka do PyCharma

[![Build](https://github.com/mmarcinmichal/pycharm-qmd/actions/workflows/build.yml/badge.svg)](https://github.com/mmarcinmichal/pycharm-qmd/actions/workflows/build.yml)

Uruchamianie komórek Pythona w dokumentach Quarto (`.qmd`) w stylu RStudio. Klikasz ▶ przy komórce,
a wynik pojawia się bezpośrednio pod nią w edytorze.

## Funkcje

- ▶ w marginesie przy każdej komórce ```` ```{python} ```` (uruchom komórkę) i ⏫ (uruchom wszystkie powyżej).
- Wyniki rysowane inline pod komórką: stdout, stderr, wartość ostatniego wyrażenia (`;` na końcu ją ukrywa),
  tracebacki z **prawdziwymi numerami linii w pliku .qmd**, wykresy matplotlib.
- Każdy wynik ma przyciski „Copy” i „✕” oraz status, licznik wykonań `[n]` i czas trwania.
- Trwała sesja Pythona per dokument: zmienne są widoczne między komórkami, jak w notebooku.
- **Dwa silniki, wybierane automatycznie:**
  - **Jupyter (ipykernel)**: używany, gdy interpreter ma `ipykernel` i `jupyter_client`. Tak samo wykonuje kod Quarto.
    Daje pełne IPython: wszystkie magie łącznie z `%%`, `clear_output`, bogate repr, poprawne przerywanie
    i wykresy w jakości retina.
  - **Wbudowany**: czysty Python 3.8+, bez dodatkowych pakietów. Jest automatycznym fallbackiem.
  - Wymuszenie silnika: `-Dqmd.engine=jupyter|builtin` w *Help → Edit Custom VM Options*
    albo zmienna środowiskowa `QMD_ENGINE`. Aktywny silnik widać na pasku nad edytorem.
- **Run All i Run Above zatrzymują się na pierwszym błędzie**, jak `quarto render`. Kolejne komórki dostają
  status „skipped”. **Interrupt** anuluje też komórki czekające w kolejce.
- Interpreter projektu (Settings → Python Interpreter), w tym venv i conda. Jeśli projekt nie ma
  interpretera, używany jest `python` z PATH.
- **Tabele pandas** (DataFrame/Series) są rysowane natywnie w edytorze: wyrównane liczby, paski wierszy, `⋮` przy
  przycięciu (według opcji pandas `display.max_rows` i `min_rows`) oraz rozmiar `N rows × M columns`.
  „Copy” kopiuje tabelę jako TSV, gotową do wklejenia w Excelu.
- **Interaktywne wykresy Plotly** oraz każdy wynik HTML (np. pandas Styler) pojawiają się w osadzonej przeglądarce
  (JCEF) pod komórką. plotly.js jest ładowany lokalnie z pakietu `plotly` w Twoim środowisku, bez internetu.
  `fig.show()` działa w obu silnikach. W ciemnym motywie IDE wykresy dostają szablon `plotly_dark`.
  Przycisk „Open ↗” otwiera wynik w zwykłej przeglądarce.
- **Quarto Preview** (Ctrl+Shift+K, jak w RStudio) uruchamia `quarto preview` i pokazuje podgląd w karcie IDE,
  który odświeża się po każdym zapisie. **Quarto Render** uruchamia `quarto render` i otwiera wynik: HTML w IDE,
  a PDF i DOCX w aplikacji systemowej. Oba pokazują log w oknie Run z przyciskiem Stop. `QUARTO_PYTHON` wskazuje
  ten sam interpreter, w którym działają komórki. Quarto CLI jest szukane w PATH, `QUARTO_PATH` i typowych
  katalogach instalacji (także w tym dołączonym do RStudio i Positron).
- Działają `display()`, `input()` (okno dialogowe), `!polecenie`, `%pip install …`, `%matplotlib` (ignorowane, wykresy są zawsze inline),
  `%cd`, `%time` oraz paski postępu ze znakiem `\r`.
- Pasek nad edytorem: Run All, Run Above, Interrupt, Restart, Restart & Run All, Clear Outputs oraz stan sesji.
- `#| eval: false` jest pomijane przez Run All i Run Above. Kliknięcie ▶ uruchamia komórkę mimo tego.
- Podświetlanie składni i podpowiedzi Pythona wewnątrz bloków `{python}`. Plik `.qmd` otwiera się jako Markdown,
  więc działa też podgląd.

## Skróty (jak w RStudio)

| Akcja                         | Windows/Linux       | macOS              |
|-------------------------------|---------------------|--------------------|
| Uruchom komórkę               | Ctrl+Shift+Enter    | Cmd+Shift+Enter    |
| Uruchom zaznaczenie / linię   | Ctrl+Enter          | Cmd+Enter          |
| Uruchom wszystkie             | Ctrl+Alt+R          | Cmd+Alt+R          |
| Uruchom wszystkie powyżej     | Ctrl+Alt+P          | Cmd+Alt+P          |
| Quarto Preview                | Ctrl+Shift+K        | Cmd+Shift+K        |

Skróty mają pierwszeństwo tylko w plikach `.qmd`. Gdy kursor jest poza komórką, Ctrl+Enter i Ctrl+Shift+Enter
działają normalnie. Wszystkie akcje są też w menu kontekstowym edytora i w Tools → **Quarto**.

## Instalacja

1. Pobierz ZIP: artefakt `plugin-zip` z ostatniego przebiegu [GitHub Actions](https://github.com/mmarcinmichal/pycharm-qmd/actions)
   albo zbuduj go sam (`gradlew buildPlugin` → `build/distributions/`).
2. `Settings → Plugins → ⚙ → Install Plugin from Disk…` i wskaż ZIP.
3. Zrestartuj PyCharma i otwórz `samples/demo.qmd`.

## Kompatybilność

| PyCharm            | Build | Status                                   |
|--------------------|-------|------------------------------------------|
| 2026.3 – 2026.3.x  | 263.* | wspierany, sprawdzany przez Plugin Verifier |

Wtyczka jest kompilowana przeciwko najniższej wspieranej wersji (2026.3). Przy każdym pushu
[IntelliJ Plugin Verifier](https://github.com/JetBrains/intellij-plugin-verifier) sprawdza zgodność binarną
z obiema granicami zakresu (`verifierPycharmVersions` w `gradle.properties`). Zakres nie jest otwarty w górę:
nowa linia PyCharma (264.*) zostanie dodana po weryfikacji.

## Budowanie i rozwój

Wystarczy Git i dowolna Java 17+ do uruchomienia Gradle. Build sam pobiera PyCharma 2026.3 (wersja z
`platformVersion`), a gdy w systemie nie ma JDK 25, także JDK 25 (toolchain przez foojay).

```shell
./gradlew buildPlugin   # -> build/distributions/*.zip
./gradlew test          # testy headless, w tym prawdziwe wykonanie komórek przez kernel
./gradlew verifyPlugin  # Plugin Verifier dla wersji z verifierPycharmVersions
./gradlew runIde        # PyCharm w piaskownicy z załadowaną wtyczką
```

Testy kernela wymagają Pythona 3 z `ipykernel jupyter_client pandas matplotlib` w PATH. Test Plotly uruchamia się
tylko wtedy, gdy zmienna `QMD_TEST_PYTHON` wskazuje interpreter z zainstalowanym `plotly`.

**Opcjonalne ustawienia lokalne** trzymaj w `~/.gradle/gradle.properties` (nigdy w repozytorium):

```properties
# użyj zainstalowanego PyCharma zamiast pobierać go (albo zmienna PYCHARM_PATH)
pycharmPath=<katalog instalacji PyCharma>
# wskaż istniejący JDK 25, np. JBR z PyCharma, zamiast pobierać toolchain
org.gradle.java.installations.paths=<katalog JDK 25>
```

CI (`.github/workflows/build.yml`) na każdy push i pull request buduje wtyczkę, uruchamia testy z prawdziwym
Pythonem, publikuje ZIP jako artefakt i uruchamia Plugin Verifier.

## Architektura

```
src/main/kotlin/dev/qmd/pycharm/
  QmdChunks.kt          parser komórek (front matter, zagnieżdżone bloki ````, opcje #|)
  QmdKernel.kt          proces Pythona + protokół JSON-lines (stdin/stdout)
  QmdKernelService.kt   jeden kernel na plik .qmd, wybór interpretera, input()
  QmdOutputs.kt         model wyników, renderer inlayów (tekst, obrazy, tabele), segmenty, menedżer wyników
  QmdHtmlOutput.kt      HTML/Plotly w osadzonej przeglądarce JCEF, „Open in browser”
  QmdQuarto.kt          Quarto Render / Preview, wyszukiwanie Quarto CLI
  QmdCommands.kt        Run chunk/all/above/below/selection, interrupt, restart, clear
  QmdIdeIntegration.kt  ikony w marginesie, język dla {python}, ActionPromoter, pasek, myszka
  QmdActions.kt         akcje IDE
src/main/resources/qmd/
  qmd_kernel.py         kernel: trwała przestrzeń nazw, przechwytywanie fd 1/2, display, magie
  qmd_mpl_backend.py    backend matplotlib: plt.show() wysyła PNG do IDE
  qmd_display.py        tabele pandas (JSON), Plotly (JSON + lokalny plotly.js), formatter IPython
```

`qmd_kernel.py` to jeden most z dwoma silnikami. Z ipykernel uruchamia prawdziwy kernel Jupyter
(przez `jupyter_client`) i tłumaczy komunikaty iopub na własny protokół JSON-lines. Bez ipykernel wykonuje kod sam.
Strona Kotlinowa nie wie, który silnik działa. Tracebacki z obu silników są przepisywane na numery linii pliku `.qmd`.

Pomysły z prototypu „Quarto Cells” wcielone w tę wersję: silnik Jupyter, stop-on-error, `clear_output`,
`eval: no/off`, wcięcie fence do 3 spacji (CommonMark) oraz limit rozmiaru obrazów.

## Ograniczenia

- Wykonywane są tylko komórki Pythona. `{r}`, `{bash}` itd. są podświetlane, ale nie uruchamiane.
- Wyniki żyją w pamięci IDE do zamknięcia projektu i nie są zapisywane do pliku.
- Silnik wbudowany na Windows nie przerwie blokującego wywołania C, np. `time.sleep`. Silnik Jupyter przerywa poprawnie.
- Bardzo szerokie tabele są przycinane do szerokości edytora (pełne dane daje „Copy”). Widgety ipywidgets nie są obsługiwane.
- W silniku wbudowanym nie działają magie komórkowe `%%…` (w Jupyterze działają).
