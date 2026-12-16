# Packaged browser fallback fonts

- Unmodified variable font from [Google Fonts](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosanssc/NotoSansSC%5Bwght%5D.ttf), commit `45e3d5269e4a17d823f6d84470bc084dc5ae46f6`.
- Retrieved 2026-10-23; contains the original font and [license notice](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosanssc/OFL.txt), not a modified/subset build.
- `noto_sans_sc.ttf`: 17,772,300 bytes; SHA-256 `a3041811a78c361b1de50f953c805e0244951c21c5bd412f7232ef0d899af0da`.
- Original license and copyright notices for these Noto fonts are included in `OFL-NotoFonts.txt`.
- Packaged for graphical Chinese glyph fallback without a third-party font request at runtime. This is not complete Unicode/emoji font coverage or an IME implementation.

## Noto Sans Math

- Unmodified [regular font](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosansmath/NotoSansMath-Regular.ttf), same Google Fonts commit; retrieved 2026-10-23.
- `noto_sans_math.ttf`: 1,015,396 bytes; SHA-256 `3f495fe933c06786e4d5f6d86b8ee70b6753a68ee3b9d87528726de0f6e2c47d`.
- Its cmap includes the pending preview's U+21B3 arrow, absent from the packaged SC font. The [original notice](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosansmath/OFL.txt) uses the same SIL OFL 1.1 terms, with a newer FAQ URL.

## Symbols and emoji

Unmodified Google Fonts files from the same commit, retrieved 2026-12-15 (SIL OFL 1.1). Noto Emoji uses monochrome outlines for the Wasm renderer.

- [`noto_sans_symbols.ttf`](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosanssymbols/NotoSansSymbols%5Bwght%5D.ttf): 372,684 bytes; SHA-256 `f7e7e04b4a24b6c78893d50cbfd2b2f6cae49617ab047bfef668d252adb128f7`.
- [`noto_sans_symbols_2.ttf`](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notosanssymbols2/NotoSansSymbols2-Regular.ttf): 1,233,128 bytes; SHA-256 `7d5fb73b7ca67a6798101741f5d280a3d016a56a197afcd4199dbb57b4b82a21`.
- [`noto_emoji.ttf`](https://github.com/google/fonts/blob/45e3d5269e4a17d823f6d84470bc084dc5ae46f6/ofl/notoemoji/NotoEmoji%5Bwght%5D.ttf): 1,982,596 bytes; SHA-256 `de6c18832938afc99caf132b39d6a30a19bac7f2e812e28db2535b4608d27551`.
