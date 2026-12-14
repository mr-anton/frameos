const MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC']
const DAYS = [31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]
const THEMES = {
  custom: ['#102033', '#214A4F', '#F6EFE7', '#D69A5E', '#D8C6AD', '#5C7478'],
  ember: ['#102033', '#214A4F', '#F6EFE7', '#D69A5E', '#D8C6AD', '#5C7478'],
  classicLight: ['#F8F5EE', '#FFFFFF', '#111111', '#111111', '#111111', '#D2D2D2'],
  classicDark: ['#050607', '#171A1F', '#FFFFFF', '#FFFFFF', '#FFFFFF', '#4C5563'],
  sepia: ['#F1E3C6', '#D8B982', '#2D2115', '#8A4F23', '#6B4A2C', '#BFA77F'],
  forest: ['#0F2A22', '#23483A', '#F1F5DD', '#D8A84E', '#BDD3A6', '#587264'],
  ocean: ['#08233A', '#14556B', '#EEF8F6', '#7CC8C2', '#B8DDE0', '#486F7B'],
  plum: ['#26172F', '#56395E', '#FFF3EA', '#D8A1B8', '#D8C1D9', '#75607C'],
  terracotta: ['#3B211B', '#8E4D38', '#FFF1E4', '#E7A95E', '#E8C0A3', '#8F6B5D'],
  slate: ['#18212B', '#344155', '#F4F0E8', '#B7C4D8', '#D7DDE7', '#697789'],
  sage: ['#E6E8D8', '#C3CBB1', '#1F2A1F', '#6D7F45', '#52613C', '#A8B092'],
  sand: ['#EFE4CE', '#CBAF82', '#2A241B', '#B06A3B', '#6D5940', '#BAA783'],
  rose: ['#2B1820', '#693345', '#FFF1F4', '#E6A0A8', '#E7C3C8', '#78535D'],
  midnight: ['#07111F', '#142B46', '#EFF6FF', '#D6B15E', '#C9D8E6', '#465C78']
}

function clamp(value, min, max) { return Math.max(min, Math.min(max, value)) }
function leap(year) { return year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0) }
function monthDays(year, month) { return month === 2 && leap(year) ? 29 : DAYS[month - 1] }
function parseDate(value) {
  const match = String(value || '').match(/^(\d{4})-(\d{2})-(\d{2})/)
  if (!match) return null
  const y = Number(match[1]), m = Number(match[2]), d = Number(match[3])
  if (m < 1 || m > 12 || d < 1 || d > monthDays(y, m)) return null
  return { y, m, d }
}
function dayOfYear(date) {
  let total = date.d
  for (let month = 1; month < date.m; month++) total += monthDays(date.y, month)
  return total
}
function utcDay(date) { return Math.floor(Date.UTC(date.y, date.m - 1, date.d) / 86400000) }
function validColor(value, fallback) { return /^#[0-9a-fA-F]{6}$/.test(String(value || '').trim()) ? String(value).trim() : fallback }
function percent(value) { return (Math.round(value * 10) / 10).toFixed(1) + '%' }
// At most `maxLines` lines of `maxChars`; what does not fit ends the last in "…".
function wrap(value, maxChars, maxLines = 3) {
  const words = String(value || '').trim().replace(/\s+/g, ' ').split(' ').filter(Boolean)
  const lines = []
  let current = []
  let i = 0
  for (; i < words.length; i++) {
    const next = current.concat(words[i]).join(' ')
    if (next.length > maxChars && current.length) {
      lines.push(current.join(' '))
      current = []
      if (lines.length === maxLines) break
    }
    current.push(words[i])
  }
  if (current.length && lines.length < maxLines) {
    lines.push(current.join(' '))
    i = words.length
  }
  if (i < words.length && lines.length) lines[lines.length - 1] = lines[lines.length - 1].replace(/[.,;:]*$/, '') + '…'
  return lines
}

function Dot({ x, y, r, state, colors, done, future }) {
  if (state === 'today') return <g><circle cx={x} cy={y} r={r * 1.85} fill="none" stroke={colors.accent} strokeWidth={Math.max(1.2, r * 0.45)} /><circle cx={x} cy={y} r={r * 0.82} fill={colors.accent} /></g>
  // In black and white a day to come is a ring, not a grey dot.
  if (state !== 'done' && colors.hollow) return <circle cx={x} cy={y} r={Math.max(0.8, r - 0.5)} fill="none" stroke={future || colors.remaining} strokeWidth={1} />
  return <circle cx={x} cy={y} r={r} fill={state === 'done' ? (done || colors.completed) : (future || colors.remaining)} />
}

// A month label over the grid's dots: the text once in the background colour
// with a thick stroke knocks the dots out behind it, then the sharp text.
function MonthLabel({ x, y, size, colors, label, anchor = 'start' }) {
  return <g>
    <text x={x} y={y} textAnchor={anchor} fontFamily="PT Sans" fontSize={size} fontWeight="700" fill={colors.start} stroke={colors.start} strokeWidth={size * 0.45} strokeLinejoin="round">{label}</text>
    <text x={x} y={y} textAnchor={anchor} fontFamily="PT Sans" fontSize={size} fontWeight="700" fill={colors.text}>{label}</text>
  </g>
}

// A month-start donut: accent ring with a hole, no outer ring.
function MonthStart({ x, y, r, colors }) {
  return <circle cx={x} cy={y} r={r * 0.72} fill="none" stroke={colors.accent} strokeWidth={r * 0.56} />
}

function lightness(hex) {
  const n = parseInt(String(hex).substring(1), 16)
  return (((n >> 16) & 255) * 0.299 + ((n >> 8) & 255) * 0.587 + (n & 255) * 0.114) / 255
}

function hslHex(h, s, l) {
  const c = s * (1 - Math.abs(2 * l - 1)), x = c * (1 - Math.abs(((h / 60) % 2) - 1)), m = l - c / 2
  const rgb = h < 60 ? [c, x, 0] : h < 120 ? [x, c, 0] : h < 180 ? [0, c, x] : h < 240 ? [0, x, c] : h < 300 ? [x, 0, c] : [c, 0, x]
  const ch = (v) => Math.round((v + m) * 255).toString(16).padStart(2, '0')
  return '#' + rgb.map(ch).join('')
}

function mixHex(a, b, t) {
  const ch = (hex, i) => parseInt(hex.substring(1 + i * 2, 3 + i * 2), 16)
  const out = []
  for (let i = 0; i < 3; i++) out.push(Math.round(ch(a, i) * t + ch(b, i) * (1 - t)).toString(16).padStart(2, '0'))
  return '#' + out.join('')
}

// The gradient palette: a day's colour turns smoothly through the hue
// circle across the year, days to come the same colour faded toward the
// ground. Null (the theme's own colours) on a panel with no colour, or
// under High contrast.
function gradientInk(h, colors) {
  const lightBg = lightness(colors.start) > 0.5
  return hslHex(h, lightBg ? 0.65 : 0.72, lightBg ? 0.45 : 0.62)
}

function gradientFaded(h, colors) {
  return mixHex(gradientInk(h, colors), colors.start, 0.42)
}

function dayColors(p, total, colors, app) {
  if (app.state.gradient !== true) return null
  if ((app.state.contrast || 'auto') === 'high' || app.frame.color === false) return null
  const h = ((p.count - 1) / Math.max(1, total - 1)) * 360
  return { h, done: gradientInk(h, colors), future: gradientFaded(h, colors) }
}

// A whole life's gradient dots merged into one path a few degrees of hue:
// thousands of days stay a few dozen elements, so the render stays quick
// and the text keeps its place. Today is the caller's to draw.
function gradientLifePaths(points, total, lived, colors, r) {
  const step = 4
  const buckets = new Map()
  for (const p of points) {
    const i = p.count - 1
    if (i === lived) continue
    const h = ((i) / Math.max(1, total - 1)) * 360
    const s = (Math.round(h / step) * step) % 360
    const key = (i < lived ? 'd' : 'f') + s
    let bucket = buckets.get(key)
    if (!bucket) {
      bucket = { done: i < lived, s, arcs: [] }
      buckets.set(key, bucket)
    }
    bucket.arcs.push(circleArc(p.x, p.y, r))
  }
  const paths = []
  for (const bucket of buckets.values()) {
    const fill = bucket.done ? gradientInk(bucket.s, colors) : gradientFaded(bucket.s, colors)
    paths.push(<path key={`${bucket.done ? 'd' : 'f'}${bucket.s}`} d={bucket.arcs.join('')} fill={fill} />)
  }
  return paths
}


// Each month keeps its place in the colour circle (January innermost):
// days done are its colour at full strength, days to come the same colour
// faded, so the months stay apart along the spiral instead of one chain.
// A panel with no colour, or High contrast, keeps the original inks.
// Neighbouring months jump ~140° in hue (and differ in lightness), so the
// step from one month to the next is visible at a glance instead of a
// smooth rainbow drift.
// One closed circle as two arcs, so a whole colour of dots merges into a
// single <path> instead of hundreds of elements: the turning spiral is
// redrawn every refresh and must stay cheap.
function circleArc(x, y, r) {
  const rr = r.toFixed(1), d = (2 * r).toFixed(1)
  return `M${(x - r).toFixed(1)},${y.toFixed(1)} a${rr},${rr} 0 1,0 ${d},0 a${rr},${rr} 0 1,0 ${-2 * r.toFixed(1)},0 `
}

// Any number of dots on an Archimedean spiral out from the first one, which
// is the centre every dot is measured from: dots one pitch apart along the
// arm and between turns, no break. Days of the year, or weeks of a life.
function spiralOf(total, cx, cy, maxR) {
  const points = []
  let angle = 0, radius = 0.55
  for (let count = 1; count <= total; count++) {
    if (count > 1) {
      const da = 1 / Math.max(radius, 0.55)
      angle += da
      radius += da / (2 * Math.PI)
    }
    points.push({ angle, radius, count })
  }
  const x0 = Math.sin(points[0].angle) * points[0].radius
  const y0 = -Math.cos(points[0].angle) * points[0].radius
  let maxD = 0
  for (const p of points) {
    p.dx = Math.sin(p.angle) * p.radius - x0
    p.dy = -Math.cos(p.angle) * p.radius - y0
    maxD = Math.max(maxD, Math.hypot(p.dx, p.dy))
  }
  const scale = maxR / Math.max(maxD, 1e-6)
  for (const p of points) {
    p.x = cx + p.dx * scale
    p.y = cy + p.dy * scale
    p.radius = Math.hypot(p.dx, p.dy) * scale
  }
  return { points, pitch: scale }
}

// The year's days on that spiral, each with its month and day.
function spiralPoints(year, cx, cy, maxR) {
  let total = 0
  for (let month = 1; month <= 12; month++) total += monthDays(year, month)
  const { points, pitch } = spiralOf(total, cx, cy, maxR)
  let count = 0
  for (let month = 1; month <= 12; month++) {
    for (let day = 1; day <= monthDays(year, month); day++) {
      count++
      const p = points[count - 1]
      p.month = month
      p.day = day
    }
  }
  return { points, pitch }
}

// High contrast where the panel shows no color: black on white, the days to
// come as rings (a grey dot vanishes when it is dithered to black and white).
// Solid inks on color e-paper, in the theme's light or dark.
function flatColors(app, colors) {
  const mode = app.state.contrast || 'auto'
  if (mode === 'high' || (mode === 'auto' && app.frame.color === false)) {
    return { start: '#FFFFFF', end: '#FFFFFF', text: '#000000', accent: '#000000', completed: '#000000', remaining: '#000000', hollow: true }
  }
  if (mode === 'auto' && app.frame.paper === true) {
    return lightness(colors.start) > 0.5
      ? { start: '#FFFFFF', end: '#FFFFFF', text: '#000000', accent: '#FF0000', completed: '#000000', remaining: '#0000FF', hollow: true }
      : { start: '#000000', end: '#000000', text: '#FFFFFF', accent: '#FFFF00', completed: '#FFFFFF', remaining: '#0000FF' }
  }
  return colors
}

export function get(app, context) {
  const W = context?.imageWidth ?? app.frame.width
  const H = context?.imageHeight ?? app.frame.height
  const unit = Math.min(W, H) / 100
  const today = parseDate(app.config.currentDate)
  const birth = parseDate(app.config.birthDate)
  const mode = app.config.mode === 'life' ? 'life' : 'year'
  const themeName = THEMES[app.config.theme] ? app.config.theme : 'ember'
  const palette = THEMES[themeName]
  const custom = themeName === 'custom'
  const themed = {
    start: custom ? validColor(app.config.startColor, palette[0]) : palette[0], end: custom ? validColor(app.config.endColor, palette[1]) : palette[1],
    text: custom ? validColor(app.config.textColor, palette[2]) : palette[2], accent: custom ? validColor(app.config.accentColor, palette[3]) : palette[3],
    completed: custom ? validColor(app.config.completedColor, palette[4]) : palette[4], remaining: custom ? validColor(app.config.remainingColor, palette[5]) : palette[5]
  }
  const colors = flatColors(app, themed)
  const margin = clamp(Math.min(W, H) * 0.045, 14, 56)
  if (!today || (mode === 'life' && !birth)) {
    const message = !today ? 'The clock value is unavailable.' : 'Use the Birth date field to start the life calendar.'
    return <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`}><defs><linearGradient id="bg" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2={W} y2={H}><stop offset="0" stopColor={colors.start} /><stop offset="1" stopColor={colors.end} /></linearGradient></defs><rect width={W} height={H} fill="url(#bg)" /><text x={W / 2} y={H / 2 - unit * 3} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={unit * 8} fill={colors.text}>Set a birth date</text><text x={W / 2} y={H / 2 + unit * 4} textAnchor="middle" fontFamily="PT Sans" fontSize={unit * 3.5} fill={colors.text}>{message}</text></svg>
  }

  if (context?.round === true) return roundPoster({ W, H, today, birth, mode, colors, app })

  // The copy above the dots on a tall or square screen, beside them on a wide one.
  const portrait = H >= W * 0.9
  // A narrow panel gives the copy a little more of its width.
  const copyShare = W < 500 ? 0.36 : 0.31
  const copyW = portrait ? W - margin * 2 : W * copyShare - margin
  const title = String(app.config.title || 'Memento mori'), subtitle = String(app.config.subtitle || '')
  const titleSize = clamp(copyW * (portrait ? 0.07 : 0.11), unit * 4.4, unit * 9.5)
  const pctSize = clamp(copyW * (portrait ? 0.17 : 0.23), unit * 8.5, unit * 22)
  // Nothing a person reads under 12 px, however small the panel.
  const bodySize = Math.max(12, clamp(copyW * 0.046, unit * 3.2, unit * 5))
  const smallSize = Math.max(12, unit * 3.2)
  const anchor = portrait ? 'middle' : 'start', copyX = portrait ? W / 2 : margin, copyY = portrait ? margin + titleSize : margin + titleSize
  const captionY = copyY + pctSize + Math.max(unit * 12, unit * 7 + smallSize * 1.3)
  const lifeDays = app.state.lifeUnit === 'days'
  const foot = mode === 'year' ? 'Each dot is one day. The ring is today.' : lifeDays ? 'Each dot is one day of a life. The ring is now.' : 'Each dot is one week. The ring is now.'
  // The foot on one line where it fits at 12 px, else its two sentences on two.
  const footOne = Math.min(clamp(unit * 3.2, 12, 22), (W - margin * 2) / (foot.length * 0.5))
  const footLines = footOne < 12 ? foot.replace('. ', '.|').split('|') : [foot]
  const footSize = footLines.length > 1 ? Math.min(12, (W - margin * 2) / (Math.max(footLines[0].length, footLines[1].length) * 0.5)) : footOne
  const gridX = portrait ? margin : W * (copyShare + 0.02)
  const gridY = portrait ? Math.max(H * 0.3, captionY + unit * 5) : margin
  const gridW = portrait ? W - margin * 2 : W - gridX - margin
  const gridH = portrait ? H - gridY - Math.max(margin * 1.7, footSize * (footLines.length + 1)) : H - margin * 2 - footSize * 1.2 * footLines.length
  const dots = []
  let stat

  if (mode === 'year') {
    const current = dayOfYear(today), total = leap(today.y) ? 366 : 365
    const stateOf = (count) => count < current ? 'done' : count === current ? 'today' : 'future'
    const gradient = dayColors({ count: current }, total, colors, app)
    // Grid: a row a month on a wide screen (its label left of the row), or
    // a column a month on a tall one where that gives bigger dots. The
    // spiral fills the box from its centre instead.
    if (app.state.layout !== 'spiral') {
      const gap = unit * 0.8
      const labelMax = Math.max(12, unit * 3.4)
      const labelGuess = clamp((gridH / 12) * 0.75, 11, labelMax)
      const labelW = Math.max(Math.min(gridW * 0.13, Math.max(unit * 9, 9 * 2.2)), labelGuess * 2.3)
      const rowsPitch = Math.min((gridW - labelW - gap) / 31, gridH / 12)
      const labelH = Math.max(9, unit * 2.2) * 1.6
      const colsPitch = Math.min(gridW / 12, (gridH - labelH) / 31)
      if (portrait && colsPitch > rowsPitch * 1.1) {
        const pitchY = colsPitch
        const pitchX = Math.min(gridW / 12, pitchY * 1.8)
        const r = clamp(pitchY * 0.2, 1.2, unit * 1.2)
        const x0 = gridX + (gridW - pitchX * 12) / 2 + pitchX / 2
        const y0 = gridY + labelH + (gridH - labelH - pitchY * 31) / 2 + pitchY / 2
        const labelSize = clamp(pitchX * 0.4, 11, labelMax)
        let count = 0
        for (let month = 1; month <= 12; month++) {
          const x = x0 + (month - 1) * pitchX
          dots.push(<MonthLabel key={`m${month}`} x={x} y={y0 - pitchY * 0.5 - labelSize * 0.5} size={labelSize} colors={colors} label={MONTHS[month - 1]} anchor="middle" />)
          for (let day = 1; day <= monthDays(today.y, month); day++) {
            count++
            const dc = gradient ? dayColors({ count }, total, colors, app) : null
            dots.push(<Dot key={`${month}-${day}`} x={x} y={y0 + (day - 1) * pitchY} r={r} state={stateOf(count)} colors={colors} done={dc?.done} future={dc?.future} />)
          }
        }
      } else {
        const pitchX = rowsPitch
        const pitchY = Math.min(gridH / 12, Math.max(pitchX * 1.8, 11 / 0.75))
        const r = clamp(pitchX * 0.2, 1.2, unit * 1.2)
        const x0 = gridX + labelW + gap + (gridW - labelW - gap - pitchX * 31) / 2 + pitchX / 2
        const y0 = gridY + (gridH - pitchY * 12) / 2 + pitchY / 2
        const labelSize = clamp(pitchY * 0.75, Math.min(11, pitchY * 0.85), labelMax)
        let count = 0
        for (let month = 1; month <= 12; month++) {
          const y = y0 + (month - 1) * pitchY
          dots.push(<MonthLabel key={`m${month}`} x={gridX} y={y + labelSize * 0.36} size={labelSize} colors={colors} label={MONTHS[month - 1]} />)
          for (let day = 1; day <= monthDays(today.y, month); day++) {
            count++
            const dc = gradient ? dayColors({ count }, total, colors, app) : null
            dots.push(<Dot key={`${month}-${day}`} x={x0 + (day - 1) * pitchX} y={y} r={r} state={stateOf(count)} colors={colors} done={dc?.done} future={dc?.future} />)
          }
        }
      }
      stat = { pct: percent(current / total * 100), caption: `Day ${current} of ${total}`, kicker: `${today.y} YEAR PROGRESS`, foot }
    } else {
    // The spiral fills the grid box: its centre is the box's centre, its
    // rim the smaller side, leaving room for the outermost dots and labels.
    const cx = gridX + gridW / 2, cy = gridY + gridH / 2
    const { points, pitch } = spiralPoints(today.y, cx, cy, Math.min(gridW, gridH) / 2 - Math.max(unit * 1.5, 8))
    const r = clamp(pitch * 0.2, 1.2, unit * 1.2)
    if (gradient) {
      for (const p of points) {
        const base = stateOf(p.count)
        const dc = dayColors(p, total, colors, app)
        if (base === 'today') dots.push(<Dot key="today" x={p.x} y={p.y} r={r} state="today" colors={colors} />)
        else if (p.day === 1) dots.push(<MonthStart key={`${p.month}-1`} x={p.x} y={p.y} r={r} colors={colors} />)
        else dots.push(<Dot key={`${p.month}-${p.day}`} x={p.x} y={p.y} r={r} state={base} colors={colors} done={dc.done} future={dc.future} />)
      }
    } else {
      const doneD = [], futureD = [], ringD = [], startD = [], todayEls = []
      for (const p of points) {
        const base = stateOf(p.count)
        if (base === 'today') todayEls.push(<Dot key="today" x={p.x} y={p.y} r={r} state="today" colors={colors} />)
        else if (p.day === 1) startD.push(circleArc(p.x, p.y, r) + circleArc(p.x, p.y, r * 0.44))
        else if (base === 'done') doneD.push(circleArc(p.x, p.y, r))
        else if (colors.hollow) ringD.push(circleArc(p.x, p.y, Math.max(0.8, r - 0.5)))
        else futureD.push(circleArc(p.x, p.y, r))
      }
      if (doneD.length) dots.push(<path key="done" d={doneD.join('')} fill={colors.completed} />)
      if (futureD.length) dots.push(<path key="future" d={futureD.join('')} fill={colors.remaining} />)
      if (ringD.length) dots.push(<path key="futureRings" d={ringD.join('')} fill="none" stroke={colors.remaining} strokeWidth={1} />)
      if (startD.length) dots.push(<path key="starts" d={startD.join('')} fill={colors.accent} fillRule="evenodd" />)
      dots.push(...todayEls)
    }
    stat = { pct: percent(current / total * 100), caption: `Day ${current} of ${total}`, kicker: `${today.y} YEAR PROGRESS`, foot }
    }
  } else {
    const years = clamp(Math.round(Number(app.config.lifeExpectancyYears) || 80), 1, 130)
    const days = utcDay(today) - utcDay(birth)
    const total = lifeDays ? Math.max(365, Math.round(years * 365)) : Math.max(52, Math.round(years * 52))
    const lived = clamp(lifeDays ? days : Math.floor(days / 7), 0, total)
    if (app.state.layout === 'spiral') {
      // The weeks on the same spiral out from the first one: birth at the
      // centre, now partway out, the weeks to come faded toward the ground.
      const cx = gridX + gridW / 2, cy = gridY + gridH / 2
      const { points, pitch } = spiralOf(total, cx, cy, Math.min(gridW, gridH) / 2 - Math.max(unit * 1.5, 8))
      const r = clamp(pitch * 0.2, 0.75, unit * 0.95)
      const gradient = app.state.gradient === true && !colors.hollow
      if (gradient) {
        dots.push(...gradientLifePaths(points, total, lived, colors, r))
        const todayP = points.find((p) => p.count - 1 === lived)
        if (todayP) dots.push(<Dot key="today" x={todayP.x} y={todayP.y} r={r} state="today" colors={colors} />)
      } else {
        // Thousands of weeks or days merge into a couple of paths: one
        // element each, which keeps the render quick and the text on top.
        const doneD = [], futureD = [], ringD = [], todayEls = []
        for (const p of points) {
          const i = p.count - 1
          if (i === lived) todayEls.push(<Dot key="today" x={p.x} y={p.y} r={r} state="today" colors={colors} />)
          else if (i < lived) doneD.push(circleArc(p.x, p.y, r))
          else if (colors.hollow) ringD.push(circleArc(p.x, p.y, Math.max(0.8, r - 0.5)))
          else futureD.push(circleArc(p.x, p.y, r))
        }
        if (doneD.length) dots.push(<path key="done" d={doneD.join('')} fill={colors.completed} />)
        if (futureD.length) dots.push(<path key="future" d={futureD.join('')} fill={colors.remaining} />)
        if (ringD.length) dots.push(<path key="futureRings" d={ringD.join('')} fill="none" stroke={colors.remaining} strokeWidth={1} />)
        dots.push(...todayEls)
      }
    } else {
      const cols = Math.ceil(Math.sqrt(total * gridW / gridH)), rows = Math.ceil(total / cols), pitch = Math.min(gridW / cols, gridH / rows), r = clamp(pitch * 0.2, 0.75, unit * 0.95)
      const x0 = gridX + (gridW - pitch * cols) / 2 + pitch / 2, y0 = gridY + (gridH - pitch * rows) / 2 + pitch / 2
      const gradient = app.state.gradient === true && !colors.hollow
      if (gradient) {
        const gridPts = []
        for (let i = 0; i < total; i++) gridPts.push({ count: i + 1, x: x0 + (i % cols) * pitch, y: y0 + Math.floor(i / cols) * pitch })
        dots.push(...gradientLifePaths(gridPts, total, lived, colors, r))
        const todayI = Math.min(lived, total - 1)
        dots.push(<Dot key="today" x={x0 + (todayI % cols) * pitch} y={y0 + Math.floor(todayI / cols) * pitch} r={r} state="today" colors={colors} />)
      } else {
        const doneD = [], futureD = [], ringD = [], todayEls = []
        for (let i = 0; i < total; i++) {
          const x = x0 + (i % cols) * pitch, y = y0 + Math.floor(i / cols) * pitch
          if (i === lived) todayEls.push(<Dot key="today" x={x} y={y} r={r} state="today" colors={colors} />)
          else if (i < lived) doneD.push(circleArc(x, y, r))
          else if (colors.hollow) ringD.push(circleArc(x, y, Math.max(0.8, r - 0.5)))
          else futureD.push(circleArc(x, y, r))
        }
        if (doneD.length) dots.push(<path key="done" d={doneD.join('')} fill={colors.completed} />)
        if (futureD.length) dots.push(<path key="future" d={futureD.join('')} fill={colors.remaining} />)
        if (ringD.length) dots.push(<path key="futureRings" d={ringD.join('')} fill="none" stroke={colors.remaining} strokeWidth={1} />)
        dots.push(...todayEls)
      }
    }
    stat = { pct: percent(lived / total * 100), caption: `${lifeDays ? 'Day' : 'Week'} ${lived + 1} of ${total}`, kicker: `${years} YEAR LIFE CALENDAR`, foot }
  }

  // The subtitle in as many lines as the column has room for above the foot.
  const subtitleTop = copyY + pctSize + unit * 19
  const lineStep = Math.max(unit * 5, bodySize * 1.2)
  const subtitleLines = clamp(Math.floor((H - margin * 2.2 - footSize * footLines.length - subtitleTop) / lineStep) + 1, 1, 6)
  const lines = wrap(subtitle, Math.max(12, Math.floor(copyW / (bodySize * 0.55))), subtitleLines)
  return <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`}><defs><linearGradient id="bg" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2={W} y2={H}><stop offset="0" stopColor={colors.start} /><stop offset="1" stopColor={colors.end} /></linearGradient></defs><rect width={W} height={H} fill="url(#bg)" />{dots}<text x={copyX} y={copyY} textAnchor={anchor} fontFamily="PT Sans" fontWeight="700" fontSize={titleSize} fill={colors.text}>{title}</text><text x={copyX} y={copyY + Math.max(unit * 5, smallSize * 1.25)} textAnchor={anchor} fontFamily="PT Sans" fontSize={smallSize} fill={colors.accent}>{stat.kicker.length * smallSize * 0.6 > copyW ? stat.kicker.replace(' YEAR ', ' ') : stat.kicker}</text><text x={copyX} y={copyY + pctSize + unit * 7} textAnchor={anchor} fontFamily="PT Sans" fontWeight="700" fontSize={pctSize} fill={colors.text}>{stat.pct}</text><text x={copyX} y={captionY} textAnchor={anchor} fontFamily="PT Sans" fontSize={smallSize} fill={colors.text}>{stat.caption}</text>{!portrait && lines.map((line, i) => <text key={i} x={copyX} y={subtitleTop + i * lineStep} textAnchor="start" fontFamily="PT Sans" fontSize={bodySize} fill={colors.text}>{line}</text>)}{footLines.map((line, i) => <text key={`f${i}`} x={W - margin} y={H - margin * 0.45 - (footLines.length - 1 - i) * footSize * 1.2} textAnchor="end" fontFamily="PT Sans" fontSize={footSize} fill={colors.text}>{line}</text>)}</svg>
}

// A round panel's whole canvas. The year is the same spiral as elsewhere,
// in the circle's lower part under the copy; a life is its weeks filling
// the circle under the copy.
function roundPoster({ W, H, today, birth, mode, colors, app }) {
  const S = Math.min(W, H)
  const cx = W / 2, cy = H / 2, k = S / 466
  const R = S / 2 - 12
  const title = String(app.config.title || 'Memento mori')
  const dots = []
  let pct, caption, kicker
  const bg = <><defs><linearGradient id="bg" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2={W} y2={H}><stop offset="0" stopColor={colors.start} /><stop offset="1" stopColor={colors.end} /></linearGradient></defs><rect width={W} height={H} fill="url(#bg)" /></>
  if (mode === 'year') {
    const current = dayOfYear(today), total = leap(today.y) ? 366 : 365
    // Grid: the year is a dial, a month to each twelfth of the circle as on
    // a clock, January at the top, its days in rows of a week from the rim
    // inwards, and the copy in the middle.
    if (app.state.layout !== 'spiral') {
      const pitch = 14 * k, r = 3.4 * k
      const outer = R - r * 1.85
      let count = 0
      for (let month = 1; month <= 12; month++) {
        const start = (month - 1) * 30 + 1.5
        for (let day = 1; day <= monthDays(today.y, month); day++) {
          count++
          const ring = Math.floor((day - 1) / 7), slot = (day - 1) % 7
          const a = ((start + (slot + 0.5) * (27 / 7)) * Math.PI) / 180
          const rr = outer - ring * pitch
          const grad = app.state.gradient === true && !colors.hollow
          const dc = grad ? dayColors({ count }, total, colors, app) : null
          dots.push(<Dot key={`${month}-${day}`} x={cx + Math.sin(a) * rr} y={cy - Math.cos(a) * rr} r={r} state={count < current ? 'done' : count === current ? 'today' : 'future'} colors={colors} done={dc?.done} future={dc?.future} />)
        }
        const mid = (((month - 1) * 30 + 15) * Math.PI) / 180
        const lr = outer - 5 * pitch - 6 * k
        const size = Math.max(14, 14 * k)
        dots.push(<text key={`m${month}`} x={cx + Math.sin(mid) * lr} y={cy - Math.cos(mid) * lr + size * 0.35} textAnchor="middle" fontFamily="PT Sans" fontSize={size} fill={colors.text} opacity={0.75}>{MONTHS[month - 1]}</text>)
      }
      pct = percent(current / total * 100)
      caption = `Day ${current} of ${total}`
      kicker = `${today.y}`
      const inner = outer - 5 * pitch - 24 * k
      const fit = (text, size, width) => Math.min(size, width / (text.length * 0.55))
      return <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`}>{bg}{dots}
        <text x={cx} y={cy - inner * 0.46} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={fit(title, 20 * k, inner * 1.5)} fill={colors.text}>{title}</text>
        <text x={cx} y={cy - inner * 0.27} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 14 * k)} fill={colors.accent}>{kicker}</text>
        <text x={cx} y={cy + 22 * k} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={58 * k} fill={colors.text}>{pct}</text>
        <text x={cx} y={cy + inner * 0.5} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 15 * k)} fill={colors.text}>{caption}</text>
      </svg>
    }
    // The spiral sits below the copy in the circle's lower part: the year
    // has no empty middle for the title as the dial had.
    const scx = cx, scy = cy + R * 0.34
    const { points, pitch } = spiralPoints(today.y, scx, scy, R * 0.62)
    const r = Math.max(1.2, pitch * 0.2)
    if (dayColors(points[0], total, colors, app)) {
      for (const pt of points) {
        const base = pt.count < current ? 'done' : pt.count === current ? 'today' : 'future'
        const dc = dayColors(pt, total, colors, app)
        if (base === 'today') dots.push(<Dot key="today" x={pt.x} y={pt.y} r={r} state="today" colors={colors} />)
        else if (pt.day === 1) dots.push(<MonthStart key={`${pt.month}-1`} x={pt.x} y={pt.y} r={r} colors={colors} />)
        else dots.push(<Dot key={`${pt.month}-${pt.day}`} x={pt.x} y={pt.y} r={r} state={base} colors={colors} done={dc.done} future={dc.future} />)
      }
    } else {
      const doneD = [], futureD = [], ringD = [], startD = [], todayEls = []
      for (const pt of points) {
        const base = pt.count < current ? 'done' : pt.count === current ? 'today' : 'future'
        if (base === 'today') todayEls.push(<Dot key="today" x={pt.x} y={pt.y} r={r} state="today" colors={colors} />)
        else if (pt.day === 1) startD.push(circleArc(pt.x, pt.y, r) + circleArc(pt.x, pt.y, r * 0.44))
        else if (base === 'done') doneD.push(circleArc(pt.x, pt.y, r))
        else if (colors.hollow) ringD.push(circleArc(pt.x, pt.y, Math.max(0.8, r - 0.5)))
        else futureD.push(circleArc(pt.x, pt.y, r))
      }
      if (doneD.length) dots.push(<path key="done" d={doneD.join('')} fill={colors.completed} />)
      if (futureD.length) dots.push(<path key="future" d={futureD.join('')} fill={colors.remaining} />)
      if (ringD.length) dots.push(<path key="futureRings" d={ringD.join('')} fill="none" stroke={colors.remaining} strokeWidth={1} />)
      if (startD.length) dots.push(<path key="starts" d={startD.join('')} fill={colors.accent} fillRule="evenodd" />)
      dots.push(...todayEls)
    }
    pct = percent(current / total * 100)
    caption = `Day ${current} of ${total}`
    kicker = `${today.y}`
    const fit = (text, size, width) => Math.min(size, width / (text.length * 0.55))
    return <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`}>{bg}{dots}
      <text x={cx} y={cy - R * 0.8} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={fit(title, 20 * k, R * 1.2)} fill={colors.text}>{title}</text>
      <text x={cx} y={cy - R * 0.66} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 14 * k)} fill={colors.accent}>{kicker}</text>
      <text x={cx} y={cy - R * 0.48} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={Math.max(20, 44 * k)} fill={colors.text}>{pct}</text>
      <text x={cx} y={cy - R * 0.34} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 15 * k)} fill={colors.text}>{caption}</text>
    </svg>
  }
  const years = clamp(Math.round(Number(app.config.lifeExpectancyYears) || 80), 1, 130)
  const days = utcDay(today) - utcDay(birth)
  const lifeDays = app.state.lifeUnit === 'days'
  const total = lifeDays ? Math.max(365, Math.round(years * 365)) : Math.max(52, Math.round(years * 52))
  const lived = clamp(lifeDays ? days : Math.floor(days / 7), 0, total)
  pct = percent(lived / total * 100)
  caption = `${lifeDays ? 'Day' : 'Week'} ${lived + 1} of ${total}`
  kicker = `${years} YEAR LIFE CALENDAR`
  // The spiral layout: the weeks on the same spiral, birth at the centre.
  if (app.state.layout === 'spiral') {
    const { points: spiralPts, pitch } = spiralOf(total, cx, cy + R * 0.34, R * 0.62)
    const r = Math.max(0.75, pitch * 0.2)
    const gradient = app.state.gradient === true && !colors.hollow
    if (gradient) {
      dots.push(...gradientLifePaths(spiralPts, total, lived, colors, r))
      const todayP = spiralPts.find((p) => p.count - 1 === lived)
      if (todayP) dots.push(<Dot key="today" x={todayP.x} y={todayP.y} r={r} state="today" colors={colors} />)
    } else {
      const doneD = [], futureD = [], ringD = [], todayEls = []
      for (const p of spiralPts) {
        const i = p.count - 1
        if (i === lived) todayEls.push(<Dot key="today" x={p.x} y={p.y} r={r} state="today" colors={colors} />)
        else if (i < lived) doneD.push(circleArc(p.x, p.y, r))
        else if (colors.hollow) ringD.push(circleArc(p.x, p.y, Math.max(0.8, r - 0.5)))
        else futureD.push(circleArc(p.x, p.y, r))
      }
      if (doneD.length) dots.push(<path key="done" d={doneD.join('')} fill={colors.completed} />)
      if (futureD.length) dots.push(<path key="future" d={futureD.join('')} fill={colors.remaining} />)
      if (ringD.length) dots.push(<path key="futureRings" d={ringD.join('')} fill="none" stroke={colors.remaining} strokeWidth={1} />)
      dots.push(...todayEls)
    }
    return <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`}>{bg}{dots}
      <text x={cx} y={cy - R * 0.8} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={Math.min(22 * k, (R * 1.2) / (title.length * 0.55))} fill={colors.text}>{title}</text>
      <text x={cx} y={cy - R * 0.66} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 13 * k)} fill={colors.accent}>{kicker}</text>
      <text x={cx} y={cy - R * 0.48} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={Math.max(20, 44 * k)} fill={colors.text}>{pct}</text>
      <text x={cx} y={cy - R * 0.34} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 15 * k)} fill={colors.text}>{caption}</text>
    </svg>
  }
  // The weeks on a square lattice inside the circle and below the copy, its
  // pitch the largest that holds them all.
  const top = cy - R * 0.12
  const pointsFor = (p) => {
    const out = []
    const rows = Math.floor((cy + R - p / 2 - top) / p)
    for (let row = 0; row < rows; row++) {
      const y = top + p / 2 + row * p
      const half = Math.sqrt(Math.max(0, (R - p / 2) ** 2 - (y - cy) ** 2))
      const n = Math.floor((half * 2) / p) + 1
      for (let i = 0; i < n; i++) out.push([cx - ((n - 1) * p) / 2 + i * p, y])
    }
    return out
  }
  let low = 0.5, high = R
  for (let i = 0; i < 20; i++) {
    const mid = (low + high) / 2
    if (pointsFor(mid).length >= total) low = mid
    else high = mid
  }
  const points = pointsFor(low), r = Math.max(0.75, low * 0.3)
  const gradient = app.state.gradient === true && !colors.hollow
  if (gradient) {
    const latPts = []
    for (let i = 0; i < total; i++) latPts.push({ count: i + 1, x: points[i][0], y: points[i][1] })
    dots.push(...gradientLifePaths(latPts, total, lived, colors, r))
    const todayI = Math.min(lived, total - 1)
    dots.push(<Dot key="today" x={points[todayI][0]} y={points[todayI][1]} r={r} state="today" colors={colors} />)
  } else {
    const doneD = [], futureD = [], ringD = [], todayEls = []
    for (let i = 0; i < total; i++) {
      const x = points[i][0], y = points[i][1]
      if (i === lived) todayEls.push(<Dot key="today" x={x} y={y} r={r} state="today" colors={colors} />)
      else if (i < lived) doneD.push(circleArc(x, y, r))
      else if (colors.hollow) ringD.push(circleArc(x, y, Math.max(0.8, r - 0.5)))
      else futureD.push(circleArc(x, y, r))
    }
    if (doneD.length) dots.push(<path key="done" d={doneD.join('')} fill={colors.completed} />)
    if (futureD.length) dots.push(<path key="future" d={futureD.join('')} fill={colors.remaining} />)
    if (ringD.length) dots.push(<path key="futureRings" d={ringD.join('')} fill="none" stroke={colors.remaining} strokeWidth={1} />)
    dots.push(...todayEls)
  }
  return <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`}>{bg}{dots}
    <text x={cx} y={cy - R * 0.72} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={Math.min(22 * k, (R * 1.2) / (title.length * 0.55))} fill={colors.text}>{title}</text>
    <text x={cx} y={cy - R * 0.6} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 13 * k)} fill={colors.accent}>{kicker}</text>
    <text x={cx} y={cy - R * 0.32} textAnchor="middle" fontFamily="PT Sans" fontWeight="700" fontSize={50 * k} fill={colors.text}>{pct}</text>
    <text x={cx} y={cy - R * 0.19} textAnchor="middle" fontFamily="PT Sans" fontSize={Math.max(14, 14 * k)} fill={colors.text}>{caption}</text>
  </svg>
}


// A tap on the poster switches between the theme colours and the
// gradient by day of the year.
export function onEvent(app, context) {
  if (context.event !== 'tap') return false
  frameos.setState('gradient', app.state.gradient !== true)
  return true
}
