// Package item draws item models offline with a small software rasteriser, and poses item, block
// and painting entities for the world renderer. No game client, window or GPU is involved.
//
// Geometry, display transforms, lighting equation and hand, head and slot poses follow the 26.4
// client. Inventory and first-person views reproduce the game's framing; the rest are framed to
// show the item off.
package item

import (
	"image"
	"math"
	"slices"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
)

// Views are the cameras Render accepts.
var Views = []string{"turntable", "firstperson", "thirdperson", "gui", "head"}

const maxSize = 4096

var (
	studio      = [2]vec3{unit(-.5, .9, .9), unit(.8, .3, .6)}
	worldLights = [2]vec3{unit(.2, 1, -.7), unit(-.2, 1, .7)}
	// Lighting.ITEMS_FLAT and ITEMS_3D. The client's slot space is y-down; this one is y-up.
	slotFlat, slot3D = slotLights()
)

func slotLights() (flat3, side3 [2]vec3) {
	flat := multiply(rotate(0, -22.5, 0), rotate(135, 0, 0))
	turn := multiply(rotate(0, 1.0821041*radians, 0), rotate(3.2375858*radians, 0, 0))
	side := multiply(turn, flat)
	for i, l := range worldLights {
		f := apply(flat, l[0], l[1], l[2])
		flat3[i] = vec3{f[0], -f[1], f[2]}
		side3[i] = apply(side, l[0], l[1], l[2])
	}
	return
}

func unit(x, y, z float64) vec3 {
	n := math.Sqrt(float64(x*x) + float64(y*y) + float64(z*z))
	return vec3{x / n, y / n, z / n}
}

type posed struct {
	quad   *Quad
	pose   mat
	lights *[2]vec3
	glows  bool
}

// Render draws one item.
//
// id is an item ID, or a model ID such as minecraft:block/stone when raw is set. view is one of
// Views. yaw is in degrees, positive turning the subject anticlockwise seen from above; zero shows
// a model's south face, or the player's front. pitch is the degrees the camera looks down from.
// Both are ignored by gui and firstperson, and NaN picks the recommended angle for the view and
// model. cooldown is the remaining cooldown, 1 just after use and 0 when ready. flag is
// custom_model_data flag 0. Models only the client can draw fail with ErrUnsupported.
func Render(a *assets.Assets, id string, raw bool, view string, width, height int, yaw, pitch, cooldown float64,
	flag bool) (out image.Image, err error) {
	defer catch(&err)
	if !slices.Contains(Views, view) {
		throw(ErrInvalid, "Unknown view '%s'; use one of [%s]", view, strings.Join(Views, ", "))
	}
	if width < 16 || height < 16 || width > maxSize || height > maxSize {
		throw(ErrInvalid, "Size must be 16 to %d pixels, not %dx%d", maxSize, width, height)
	}
	if math.IsInf(yaw, 0) || math.IsInf(pitch, 0) {
		throw(ErrInvalid, "Angles must be finite")
	}
	if !(cooldown >= 0 && cooldown <= 1) {
		throw(ErrInvalid, "Cooldown must be 0 to 1, not %s", javaDouble(cooldown))
	}
	id = qualify(id)
	models := newModels(a)
	layers := layers(models, id, raw, view, cooldown, flag)
	empty := true
	for _, l := range layers {
		empty = empty && len(l.Quads) == 0
	}
	if empty {
		throw(ErrUnsupported, "'%s' has nothing to draw in %s: its model has no elements or sprite layers", id, view)
	}
	pixels := width * height
	ss := 1
	if pixels <= 1<<20 {
		ss = 4
	} else if pixels <= 1<<22 {
		ss = 2
	}
	c := newCanvas(width, height, ss)
	switch view {
	case "gui":
		c.gui(layers, !raw && models.oversized(id))
	case "firstperson":
		c.firstPerson(layers)
	case "turntable":
		c.turntable(layers, yaw, pitch)
	default:
		c.mannequin(models, layers, view == "head", yaw, pitch)
	}
	return c.image(), nil
}

func layers(m *models, id string, raw bool, view string, cooldown float64, flag bool) []Layer {
	if raw {
		return []Layer{m.raw(id)}
	}
	return m.item(id, Context{displayContext(view), cooldown, flag})
}

func displayContext(view string) string {
	switch view {
	case "firstperson":
		return "firstperson_righthand"
	case "thirdperson":
		return "thirdperson_righthand"
	case "turntable":
		return "none"
	}
	return view
}

func (c *canvas) turntable(layers []Layer, yaw, pitch float64) {
	flat := true
	for _, l := range layers {
		flat = flat && !l.SideLit
	}
	if math.IsNaN(yaw) {
		yaw = 25
		if !flat {
			yaw = front(layers)
		}
	}
	if math.IsNaN(pitch) {
		pitch = 12
		if !flat {
			pitch = 22
		}
	}
	var scene []posed
	add(&scene, layers, identity(), "none", &studio, true)
	b := bounds(scene)
	centre := translate(-(b[0][0]+b[1][0])/2, -(b[0][1]+b[1][1])/2, -(b[0][2]+b[1][2])/2)
	c.frame(scene, scene, centre, yaw, pitch, .88)
}

// front turns blocks, which face north, and chests and heads, which face south, by the model's own
// slot angle.
func front(layers []Layer) float64 {
	gui := child(layers[0].Display, "gui")
	turn := 0.0
	if has(gui, "rotation") {
		turn = vector(gui["rotation"], "rotation", 2)[1]
	}
	if turn == 0 {
		return 215
	}
	return turn - 10
}

func (c *canvas) firstPerson(layers []Layer) {
	var scene []posed
	add(&scene, layers, translate(.56, -.52, -.72), "firstperson_righthand", &worldLights, true)
	c.backdrop()
	c.perspective(70)
	c.draw(scene, identity())
}

func (c *canvas) gui(layers []Layer, oversized bool) {
	// Whole slot pixels keep sprites as crisp as they are at an integer GUI scale.
	size := float64(min(c.width, c.height))
	pixel := size / 16
	if size >= 24 {
		pixel = math.Max(1, math.Floor(size*.9/18))
	}
	c.backdrop()
	c.slot(pixel)
	var scene []posed
	for _, l := range layers {
		lights := &slotFlat
		if l.SideLit {
			lights = &slot3D
		}
		add(&scene, []Layer{l}, identity(), "gui", lights, false)
	}
	c.orthographic(pixel*16, 0, 0)
	if !oversized {
		c.clip(pixel * 8)
	}
	c.draw(scene, identity())
}

func (c *canvas) mannequin(m *models, layers []Layer, worn bool, yaw, pitch float64) {
	if math.IsNaN(yaw) {
		yaw = 40
		if worn {
			yaw = -28
		}
	}
	if math.IsNaN(pitch) {
		pitch = 10
	}
	// Player models are y-down and face -z; turn the player to face the camera at yaw 0.
	body := scale(1, -1, -1)
	raise := -18.0
	if worn {
		raise = 0
	}
	arm := multiply(multiply(body, translate(-5/16.0, 2/16.0, 0)), rotate(raise, 0, 0))
	skin := m.texture("minecraft:entity/player/wide/steve")
	var focus, scene []posed
	part(&focus, skin, body, 0, 0, -4, -8, -4, 8, 8, 8, 0)
	part(&focus, skin, body, 32, 0, -4, -8, -4, 8, 8, 8, .5)
	torso := &focus
	if worn {
		torso = &scene
	}
	part(torso, skin, body, 16, 16, -4, 0, -2, 8, 12, 4, 0)
	part(torso, skin, arm, 40, 16, -3, -2, -2, 4, 12, 4, 0)
	part(torso, skin, multiply(body, translate(5/16.0, 2/16.0, 0)), 32, 48, -1, -2, -2, 4, 12, 4, 0)
	part(&scene, skin, multiply(body, translate(-1.9/16, 12/16.0, 0)), 0, 16, -2, 0, -2, 4, 12, 4, 0)
	part(&scene, skin, multiply(body, translate(1.9/16, 12/16.0, 0)), 16, 48, -2, 0, -2, 4, 12, 4, 0)
	if worn {
		hat := multiply(multiply(body, translate(0, -.25, 0)), multiply(rotate(0, 180, 0), scale(.625, -.625, -.625)))
		for _, l := range layers {
			if l.Skull { // Skulls replace the head outright and ignore the head display transform.
				for i := range l.Quads {
					focus = append(focus, posed{&l.Quads[i], multiply(body, scale(1.1875, 1.1875, 1.1875)), &studio, true})
				}
			} else {
				add(&focus, []Layer{l}, hat, "head", &studio, true)
			}
		}
	} else {
		hand := multiply(multiply(arm, rotate(-90, 0, 0)), multiply(rotate(0, 180, 0), translate(1/16.0, 2/16.0, -10/16.0)))
		add(&focus, layers, hand, "thirdperson_righthand", &studio, true)
	}
	scene = append(scene, focus...)
	b := bounds(focus)
	c.frame(scene, focus, translate(0, -(b[0][1]+b[1][1])/2, 0), yaw, pitch, .86)
}

func part(out *[]posed, skin *Texture, pose mat, u, v, x, y, z, w, h, d, grow float64) {
	quads := box(nil, skin, 64, 64, u, v, x, y, z, w, h, d, grow, false)
	for i := range quads {
		*out = append(*out, posed{&quads[i], pose, &studio, false})
	}
}

func add(out *[]posed, layers []Layer, pose mat, context string, lights *[2]vec3, glows bool) {
	for _, l := range layers {
		m := multiply(multiply(pose, display(l.Display, context)), l.Local)
		for i := range l.Quads {
			*out = append(*out, posed{&l.Quads[i], m, lights, glows})
		}
	}
}

func bounds(scene []posed) [2]vec3 {
	b := [2]vec3{{1e9, 1e9, 1e9}, {-1e9, -1e9, -1e9}}
	for _, q := range scene {
		for _, c := range q.quad.P {
			p := apply(q.pose, c[0], c[1], c[2])
			for i := 0; i < 3; i++ {
				b[0][i] = math.Min(b[0][i], p[i])
				b[1][i] = math.Max(b[1][i], p[i])
			}
		}
	}
	return b
}

// frame fits every yaw at once, so a sequence of turntable frames neither zooms nor wobbles.
func (c *canvas) frame(scene, focus []posed, centre mat, yaw, pitch, fill float64) {
	cos, sin := math.Cos(pitch*degrees), math.Abs(math.Sin(pitch*degrees))
	across, low, high := 1e-6, 1e9, -1e9
	for _, q := range focus {
		for _, k := range q.quad.P {
			p := apply(q.pose, k[0], k[1], k[2])
			r, y := math.Hypot(p[0]+centre[3], p[2]+centre[11]), (p[1]+centre[7])*cos
			across = math.Max(across, r)
			low = math.Min(low, y-float64(r*sin))
			high = math.Max(high, y+float64(r*sin))
		}
	}
	s := fill * math.Min(float64(c.width)/(2*across), float64(c.height)/math.Max(1e-6, high-low))
	c.backdrop()
	c.orthographic(s, 0, (low+high)/2)
	c.draw(scene, multiply(multiply(rotate(pitch, 0, 0), rotate(0, yaw, 0)), centre))
}
