# Packaged browser fonts

## MiSans VF

- Official site: [Xiaomi MiSans](https://hyperos.mi.com/font/).
- Official archive: [`MiSans.zip`](https://hyperos.mi.com/font-download/MiSans.zip); retrieved 2026-12-20; 227,880,072 bytes; SHA-256 `b6aa1fc827035922612df8edf36e5609bca1c5441e25cd57572204569b7b81d9`.
- Archive path: `MiSans/可变字体/MiSansVF.ttf` (unmodified original TrueType VF, Version 4.009, not subsetted or modified).
- Packaged as `misans_vf.ttf`: 20,093,424 bytes; SHA-256 `0ddef90648998900175cfdca9a6f087a2544c182f130b0ad4f7e94a03a115e79`.
- Metrics and axes: UPM 1000; `hhea` `(1044, -282, 0)`, `OS/2` typo `(890, -110, 326)`, `win` `(1044, 282)` (1.326em); supports `tnum`; `wght` range `150..700` (default `330`; Compose weight slots map Normal 400 to 330, Medium 500 to 380, SemiBold 600 to 520, Bold 700 to 630).
- Official license PDF: [`MiSans字体知识产权许可协议.pdf`](https://hyperos.mi.com/font-download/MiSans%E5%AD%97%E4%BD%93%E7%9F%A5%E8%AF%86%E4%BA%A7%E6%9D%83%E8%AE%B8%E5%8F%AF%E5%8D%8F%E8%AE%AE.pdf); 79,535 bytes; SHA-256 `4a93a27cd2bd81b3b5ecfd0a853144a876fa26938a93a68443c67d74172fcb86`. Full license text is bundled in `LICENSE-MiSans.txt`.
- In-app attribution (Settings root footer, per MiSans license section 2.1 and 2.4): `本软件使用小米 MiSans 字体`, linking to the bundled `LICENSE-MiSans.txt`.
- Packaged for primary UI and CJK rendering without third-party runtime font requests. This is not complete Unicode/emoji coverage or an IME implementation.

## Cmap first-hit coverage (fallback order)

Fallback order in Compose is `misans_vf.ttf`, `noto_sans_math.ttf`, `noto_sans_symbols.ttf`, `noto_sans_symbols_2.ttf`, then monochrome `noto_emoji.ttf` (DOM input prefers system color emoji before `'Kodex Emoji'`).

- Direct hit in `misans_vf.ttf`: `…` (U+2026), `—` (U+2014), `≤` (U+2264), `●` (U+25CF), `✓` (U+2713), `∑` (U+2211), `∫` (U+222B).
- First hit in `noto_sans_math.ttf`: `↳` (U+21B3, absent from MiSans VF), `∀` (U+2200), mathematical italic `𝑎` (U+1D44E).
- First hit in `noto_sans_symbols.ttf`: `⚙` (U+2699).
- First hit in `noto_sans_symbols_2.ttf`: `⌘` (U+2318), `⚠` (U+26A0), `🟢` (U+1F7E2).
- First hit in `noto_emoji.ttf` (monochrome in Compose; system color emoji in DOM): `✅` (U+2705), `✨` (U+2728), `🚀` (U+1F680), `📁` (U+1F4C1), `😀` (U+1F600).

## Noto Sans Math

- Unmodified [regular font](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosansmath/NotoSansMath-Regular.ttf), Google Fonts commit `45e3d5269e4a17d823f6d84470bc084dc5ae46f6`; retrieved 2026-10-23.
- `noto_sans_math.ttf`: 1,015,396 bytes; SHA-256 `3f495fe933c06786e4d5f6d86b8ee70b6753a68ee3b9d87528726de0f6e2c47d`.
- Its cmap supplies the pending preview's `↳` (U+21B3) arrow and extended mathematical symbols absent from MiSans VF. Original SIL OFL 1.1 license notices for the packaged Noto fallback fonts are included in `OFL-NotoFonts.txt` (the [original Math notice](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosansmath/OFL.txt) uses the same SIL OFL 1.1 terms, with a newer FAQ URL).

## Symbols and emoji

Unmodified Google Fonts files from the same commit, retrieved 2026-12-15 (SIL OFL 1.1; license included in `OFL-NotoFonts.txt`). Noto Emoji uses monochrome outlines for the Wasm renderer.

- [`noto_sans_symbols.ttf`](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosanssymbols/NotoSansSymbols%5Bwght%5D.ttf): 372,684 bytes; SHA-256 `f7e7e04b4a24b6c78893d50cbfd2b2f6cae49617ab047bfef668d252adb128f7`.
- [`noto_sans_symbols_2.ttf`](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosanssymbols2/NotoSansSymbols2-Regular.ttf): 1,233,128 bytes; SHA-256 `7d5fb73b7ca67a6798101741f5d280a3d016a56a197afcd4199dbb57b4b82a21`.
- [`noto_emoji.ttf`](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notoemoji/NotoEmoji%5Bwght%5D.ttf): 1,982,596 bytes; SHA-256 `de6c18832938afc99caf132b39d6a30a19bac7f2e812e28db2535b4608d27551`.
