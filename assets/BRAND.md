# QMD Editor — identyfikacja wizualna

Koncepcja: litera Q (Quarto / QMD) oraz trójkąt Play (wykonanie komórki Pythona).
Kolory: granat #132338, turkus #46D9CD, mięta #C3F9E8.
Typografia: Inter Display (napisy zamienione na krzywe; nie potrzeba instalacji fontu).

## Gdzie są pliki
- Ikona wtyczki: `src/main/resources/META-INF/pluginIcon.svg` (jasny motyw IDE) i `pluginIcon_dark.svg` (ciemny motyw IDE), 40 × 40 px, wektorowe. IDE wybiera wariant samo, `plugin.xml` nie wymaga zmian.
- Logotypy, sygnety i eksporty PNG: `assets/`. README przełącza `logo-light.svg` / `logo-dark.svg` według motywu GitHuba (element `<picture>` poniżej).

Nagłówek README z automatycznym przełączaniem logotypu według motywu GitHuba:

```html
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/logo-dark.svg">
  <img alt="QMD Editor" src="assets/logo-light.svg" width="360">
</picture>
```

Pliki `logo-mono-*` to wersje jednobarwne. `icon-*.png` to eksporty w rozdzielczościach 16–512 px.
Nie modyfikuje to funkcjonalności wtyczki. Sprawdź wygląd w rzeczywistym IDE po przebudowaniu.
