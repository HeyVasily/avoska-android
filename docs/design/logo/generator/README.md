# Logo generator

Builds the vector logo and the launcher icon from one description of the shapes. The shapes are drawn in the 1254 × 1254 space of `../avoska-logo.png`, the raster original.

| File | Contents |
|---|---|
| `logo.py` | The shapes, colours and gradients |
| `geom.py` | Paths made of lines and cubic curves, affine transforms |
| `emit.py` | Writes a scene as SVG or as an Android VectorDrawable |
| `build.py` | Writes the files below |

`build.py` writes:

- `docs/design/logo/avoska-logo.svg`: the logo on a transparent background;
- `app/src/main/res/drawable/ic_launcher_foreground.xml`: the colour layer of the adaptive icon, with the bag in a 58 dp circle at the centre of the 108 dp canvas, 4 dp inside the 66 dp safe zone;
- `app/src/main/res/drawable/ic_launcher_monochrome.xml`: the themed icon layer, one path computed with Shapely;
- `.build/logo/avoska-store-512.svg`: the source of the store icon, which is the launcher icon on its background `#ECE7FF`.

## Rebuild

From the repository root, with Python 3 and Shapely 2:

```sh
python3 -m venv .build/logo-venv
.build/logo-venv/bin/pip install shapely pillow
.build/logo-venv/bin/python docs/design/logo/generator/build.py
```

Then render the store icon at 512 × 512 with headless Chromium and save it as a 32-bit PNG, as Google Play asks:

```sh
chrome-headless-shell --screenshot="$PWD/.build/logo/store.png" --window-size=512,512 \
  --hide-scrollbars "file://$PWD/.build/logo/avoska-store-512.svg"
.build/logo-venv/bin/python -c "from PIL import Image; \
  Image.open('.build/logo/store.png').convert('RGBA').save('docs/design/logo/avoska-store-512.png', optimize=True)"
```

The background colour is set in two places: `BACKGROUND` in `build.py` and `ic_launcher_background` in `app/src/main/res/values/colors.xml`.
