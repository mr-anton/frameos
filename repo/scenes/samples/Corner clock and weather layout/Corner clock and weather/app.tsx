// A clock-and-weather widget in the top-right corner over the scene it
// wraps: the time large, under it the date, a weather icon and the
// temperature — white type straight on the picture, no box around it. The
// wrapped scene keeps the whole panel; the widget is floating chrome, so the
// wrapped scene is composited while it shows (docs/scene-layouts.md
// "Floating chrome"). The weather is fetched here, cached for half an hour:
// a layout is one app, so the Weather scene's nodes cannot be wired into it,
// and the Weather scene itself does not embed as a corner on every host.
const pad = (n) => String(n).padStart(2, '0')
const MONTHS_RU = ['янв.', 'февр.', 'мар.', 'апр.', 'мая', 'июн.', 'июл.', 'авг.', 'сент.', 'окт.', 'нояб.', 'дек.']
const MONTHS_EN = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec']
const WEATHER_MS = 30 * 60 * 1000

// The detailed weather pictograms of the repo's Weather icon set
// (repo/apps/json/weatherIcons — the set the Weather scene draws), ported
// from its SVG fragment strings to JSX elements for the same WMO codes.
// Vivid palette, line width 3, drawn in a 64x64 box.
const ICON_CLOUD =
  'M19.35 10.04A7.49 7.49 0 0 0 12 4C9.11 4 6.6 5.64 5.35 8.04A5.994 5.994 0 0 0 0 14c0 3.31 2.69 6 6 6h13c2.76 0 5-2.24 5-5 0-2.64-2.05-4.78-4.65-4.96z'
const ICON_COLORS =
  '#FFD54F #F59E0B #FDE9A8 #E8B93C #FDE9A8 #FDFEFF #7C8DA6 #DCE5F0 #93A5BD #C7D2E1 #6C7E98 #38BDF8 #A8D8F0 #FFD54F #F59E0B #9FB0C4'.split(
    ' ',
  )
const [SUN_F, SUN_S, MOON_F, MOON_S, STAR_C, CLOUD_F, CLOUD_S, BACK_F] = ICON_COLORS
const [BACK_S, DARK_F, DARK_S, RAIN_C, SNOW_C, BOLT_F, BOLT_S, FOG_C] = ICON_COLORS.slice(8)
const LW = 3
const ln = (x1, y1, x2, y2, color, w) => (
  <line x1={x1} y1={y1} x2={x2} y2={y2} stroke={color} strokeWidth={w} strokeLinecap="round" />
)
const pathEl = (d, fill, stroke, w) => (
  <path d={d} fill={fill} stroke={stroke} strokeWidth={w} strokeLinejoin="round" />
)
const cloudEl = (x, y, s, fill = CLOUD_F, stroke = CLOUD_S) => (
  <g transform={`translate(${x} ${y}) scale(${s})`}>{pathEl(ICON_CLOUD, fill, stroke, LW / s)}</g>
)
const sunEl = (cx, cy, r, rays) => {
  const lines = []
  for (let i = 0; i < 8; i++) {
    const a = (Math.PI * 2 * i) / 8 + Math.PI / 8
    lines.push(
      ln(
        cx + Math.cos(a) * (r + rays * 0.55),
        cy + Math.sin(a) * (r + rays * 0.55),
        cx + Math.cos(a) * (r + rays * 1.45),
        cy + Math.sin(a) * (r + rays * 1.45),
        SUN_S,
        LW,
      ),
    )
  }
  return (
    <g>
      <circle cx={cx} cy={cy} r={r} fill={SUN_F} stroke={SUN_S} strokeWidth={LW} />
      {lines}
    </g>
  )
}
const moonEl = (cx, cy, r) =>
  pathEl(
    `M ${cx + r * 0.45} ${cy - r} A ${r} ${r} 0 1 0 ${cx + r * 0.45} ${cy + r} A ${r * 0.78} ${r * 0.78} 0 0 1 ${cx + r * 0.45} ${cy - r} Z`,
    MOON_F,
    MOON_S,
    LW,
  )
const starEl = (x, y, s, w) => (
  <path
    d={`M ${x} ${y - s} L ${x} ${y + s} M ${x - s} ${y} L ${x + s} ${y}`}
    fill="none"
    stroke={STAR_C}
    strokeWidth={w}
    strokeLinecap="round"
  />
)
const rainEl = (len, ...xy) => {
  const lines = []
  for (let i = 0; i < xy.length; i += 2) lines.push(ln(xy[i], xy[i + 1], xy[i] - len * 0.3, xy[i + 1] + len, RAIN_C, LW))
  return <g>{lines}</g>
}
const dotsEl = (r, color, ...xy) => {
  const dots = []
  for (let i = 0; i < xy.length; i += 2) dots.push(<circle cx={xy[i]} cy={xy[i + 1]} r={r} fill={color} />)
  return <g>{dots}</g>
}
const flakesEl = (s, ...xy) => {
  const flakes = []
  for (let i = 0; i < xy.length; i += 2) {
    const x = xy[i]
    const y = xy[i + 1]
    for (let j = 0; j < 3; j++) {
      const a = (Math.PI * j) / 3 + Math.PI / 6
      flakes.push(ln(x - Math.cos(a) * s, y - Math.sin(a) * s, x + Math.cos(a) * s, y + Math.sin(a) * s, SNOW_C, LW * 0.85))
    }
  }
  return <g>{flakes}</g>
}
const boltEl = (x, y, s) => {
  const pts = [2.5, 0, -2.2, 7, 0.4, 7, -1.6, 12, 3.6, 4.6, 1, 4.6]
  let d = ''
  for (let i = 0; i < pts.length; i += 2) d += ` L ${(x + pts[i] * s).toFixed(2)} ${(y + pts[i + 1] * s).toFixed(2)}`
  return pathEl(d.replace(' L', 'M') + ' Z', BOLT_F, BOLT_S, LW * 0.75)
}
const fogEl = (x1, y, x2) => ln(x1, y, x2, y, FOG_C, LW)
const iconArt = (keyName) => {
  const high = cloudEl(9, 6, 1.9)
  const small = cloudEl(22, 26, 1.55)
  const shower = cloudEl(15, 16, 1.65)
  switch (keyName) {
    case 'clear':
      return sunEl(32, 32, 11, 7)
    case 'clear-night':
      return (
        <g>
          {moonEl(30, 32, 13)}
          {starEl(47, 16, 3, LW * 0.8)}
          {starEl(52, 30, 2, LW * 0.7)}
        </g>
      )
    case 'mostly-clear':
      return (
        <g>
          {sunEl(28, 26, 10, 6)}
          {cloudEl(28, 32, 1.15)}
        </g>
      )
    case 'mostly-clear-night':
      return (
        <g>
          {moonEl(27, 26, 11)}
          {starEl(50, 18, 2.5, LW * 0.7)}
          {cloudEl(28, 32, 1.15)}
        </g>
      )
    case 'partly':
      return (
        <g>
          {sunEl(20, 20, 8.5, 5)}
          {small}
        </g>
      )
    case 'partly-night':
      return (
        <g>
          {moonEl(20, 19, 9.5)}
          {small}
        </g>
      )
    case 'cloudy':
      return (
        <g>
          {cloudEl(24, 6, 1.15, BACK_F, BACK_S)}
          {cloudEl(7, 16, 1.9)}
        </g>
      )
    case 'fog':
      return (
        <g>
          {cloudEl(9, 2, 1.75)}
          {fogEl(16, 48, 46)}
          {fogEl(20, 54, 48)}
          {fogEl(24, 60, 48)}
        </g>
      )
    case 'drizzle':
      return (
        <g>
          {high}
          {dotsEl(1.9, RAIN_C, 24, 50, 33, 56, 42, 50, 28, 59, 38, 61)}
        </g>
      )
    case 'rain':
      return (
        <g>
          {high}
          {rainEl(9, 25, 49, 34, 52, 43, 49)}
        </g>
      )
    case 'heavy-rain':
      return (
        <g>
          {high}
          {rainEl(8, 22, 48, 30, 53, 38, 48, 46, 53)}
          {rainEl(6, 28, 44, 40, 58)}
        </g>
      )
    case 'freezing-rain':
      return (
        <g>
          {high}
          {rainEl(9, 24, 49, 33, 53)}
          {flakesEl(4.5, 43, 54)}
        </g>
      )
    case 'snow':
      return (
        <g>
          {high}
          {flakesEl(5, 24, 51, 34, 58, 44, 51)}
        </g>
      )
    case 'heavy-snow':
      return (
        <g>
          {high}
          {flakesEl(5, 22, 49, 33, 54, 44, 49)}
          {flakesEl(4, 27, 59, 39, 61)}
        </g>
      )
    case 'sleet':
      return (
        <g>
          {high}
          {rainEl(8, 25, 49)}
          {flakesEl(4.5, 35, 55)}
          {rainEl(8, 45, 49)}
        </g>
      )
    case 'showers':
      return (
        <g>
          {sunEl(19, 17, 7.5, 4.5)}
          {shower}
          {rainEl(8, 26, 52, 35, 55, 44, 52)}
        </g>
      )
    case 'showers-night':
      return (
        <g>
          {moonEl(19, 16, 8.5)}
          {shower}
          {rainEl(8, 26, 52, 35, 55, 44, 52)}
        </g>
      )
    case 'snow-showers':
      return (
        <g>
          {sunEl(19, 17, 7.5, 4.5)}
          {shower}
          {flakesEl(4.5, 26, 54, 38, 57)}
        </g>
      )
    case 'thunder':
      return (
        <g>
          {high}
          {boltEl(32, 41, 1.5)}
        </g>
      )
    case 'thunder-hail':
      return (
        <g>
          {high}
          {boltEl(28, 41, 1.4)}
          {dotsEl(2.4, SNOW_C, 43, 49, 47, 56)}
        </g>
      )
    case 'overcast':
    default:
      return (
        <g>
          {cloudEl(20, 6, 1.35, BACK_F, BACK_S)}
          {cloudEl(6, 18, 1.95, DARK_F, DARK_S)}
        </g>
      )
  }
}
const iconKeyFor = (code, isDay) => {
  if (code === 0) return isDay ? 'clear' : 'clear-night'
  if (code === 1) return isDay ? 'mostly-clear' : 'mostly-clear-night'
  if (code === 2) return isDay ? 'partly' : 'partly-night'
  if (code === 3) return 'overcast'
  if (code === 45 || code === 48) return 'fog'
  if (code >= 51 && code <= 55) return 'drizzle'
  if (code === 56 || code === 57 || code === 66 || code === 67) return 'freezing-rain'
  if (code === 61 || code === 63) return 'rain'
  if (code === 65 || code === 82) return 'heavy-rain'
  if (code === 71 || code === 73 || code === 77) return 'snow'
  if (code === 75) return 'heavy-snow'
  if (code === 80 || code === 81) return isDay ? 'showers' : 'showers-night'
  if (code === 85 || code === 86) return 'snow-showers'
  if (code === 95) return 'thunder'
  if (code === 96 || code === 99) return 'thunder-hail'
  return 'overcast'
}
function WeatherIcon({ code, isDay }) {
  return (
    <svg viewBox="0 0 64 64" className="w-[4.2vh] h-[4.2vh] shrink-0">
      {iconArt(iconKeyFor(code, isDay))}
    </svg>
  )
}

// The place's current weather, fetched at most once per WEATHER_MS and kept
// between renders. remember (2026.10.13+) may not exist on an older runtime
// or survive a deep sleeper, so a module variable backs it up; a miss only
// costs a refetch. A failed fetch falls back to the kept reading, never to
// an error: a layout that throws leaves the wrapped scene with nothing drawn.
let cachedWeather = null
const keptWeather = () => {
  try {
    return (typeof frameos.recall === 'function' && frameos.recall('weather')) || cachedWeather
  } catch {
    return cachedWeather
  }
}
function weatherFor(place) {
  const query = String(place || '').trim()
  if (!query) return null
  const kept = keptWeather()
  if (kept && kept.place === query && Date.now() - kept.at < WEATHER_MS) return kept
  try {
    const geo = frameos.fetchJson(
      'https://geocoding-api.open-meteo.com/v1/search?count=1&format=json&name=' + encodeURIComponent(query),
    )
    const hit = geo && geo.results && geo.results[0]
    if (!hit) throw new Error('Place not found: ' + query)
    const forecast = frameos.fetchJson(
      `https://api.open-meteo.com/v1/forecast?latitude=${hit.latitude}&longitude=${hit.longitude}` +
        '&current=temperature_2m,weather_code,is_day&timezone=auto',
    )
    const current = (forecast && forecast.current) || {}
    if (typeof current.temperature_2m !== 'number') throw new Error('No weather for: ' + query)
    const weather = {
      place: query,
      at: Date.now(),
      name: hit.name || query,
      temperature: current.temperature_2m,
      code: current.weather_code,
      isDay: current.is_day === 1,
    }
    cachedWeather = weather
    try {
      frameos.remember('weather', weather)
    } catch {}
    return weather
  } catch {
    return kept && kept.place === query ? kept : null
  }
}

const on = (value) => value === true || value === 'true'

export function get(app) {
  // The frame's own pages and a field being typed into get the panel without
  // the widget over them. A scene asking for the whole panel (fullScreen)
  // still gets it: a widget over a photo is the point here.
  if (app.frame.systemScene || app.frame.typing) return <yield />
  const { location, showTime, showDate, showWeather, use24h, language, corner, cornerRotateEverySeconds } = app.state
  const en = language === 'en'
  // The corner it sits in: chosen in settings, or — under Corner "auto" —
  // moving around the four corners (top-right, bottom-right, bottom-left,
  // top-left) every cornerRotateEverySeconds seconds. The minute wake lands
  // on the interval's first render, so the move happens then.
  const CORNERS = ['top-right', 'bottom-right', 'bottom-left', 'top-left']
  const CORNER_POS = {
    'top-right': 'right-[2.5vw] top-[2vh] items-end text-right',
    'top-left': 'left-[2.5vw] top-[2vh] items-start text-left',
    'bottom-right': 'right-[2.5vw] bottom-[2vh] items-end text-right',
    'bottom-left': 'left-[2.5vw] bottom-[2vh] items-start text-left',
  }
  const everySec = parseInt(cornerRotateEverySeconds, 10)
  const everyMs = (everySec > 0 ? everySec : 3600) * 1000
  const where =
    corner === 'auto' ? CORNERS[Math.floor(Date.now() / everyMs) % 4] : CORNER_POS[corner] ? corner : 'top-right'
  const now = new Date()
  // No seconds: wake the chrome once a minute, on the minute.
  frameos.setNextSleep(60 - now.getSeconds())
  const weather = on(showWeather) ? weatherFor(location) : null
  const hour = now.getHours()
  const temp =
    weather && typeof weather.temperature === 'number' ? `${Math.round(weather.temperature)}°` : null
  const timeBlock = on(showTime) ? (
    <span className="leading-none whitespace-nowrap">
      {on(use24h) ? (
        <span className="text-[7vh] font-bold">{`${pad(hour)}:${pad(now.getMinutes())}`}</span>
      ) : (
        <>
          <span className="text-[7vh] font-bold">{`${hour % 12 || 12}:${pad(now.getMinutes())}`}</span>
          <span className="text-[5vh] font-bold">{en ? (hour < 12 ? ' AM' : ' PM') : hour < 12 ? ' дп' : ' пп'}</span>
        </>
      )}
    </span>
  ) : null
  const dateBlock =
    on(showDate) || on(showWeather) ? (
      <span className="flex items-center gap-[1vw] mt-[0.8vh] whitespace-nowrap text-[3.4vh] font-semibold leading-none">
        {on(showDate) ? (
          <span>{en ? `${MONTHS_EN[now.getMonth()]} ${now.getDate()}` : `${now.getDate()} ${MONTHS_RU[now.getMonth()]}`}</span>
        ) : null}
        {on(showWeather) ? (
          <>
            {weather ? <WeatherIcon code={weather.code} isDay={weather.isDay} /> : null}
            <span>{temp || '--°'}</span>
          </>
        ) : null}
      </span>
    ) : null
  return (
    <div className="relative flex w-full h-full">
      <div className="flex flex-col flex-1 min-h-0">
        <yield />
      </div>
      <div className={`absolute ${CORNER_POS[where]} flex flex-col text-white`}>
        {timeBlock}
        {dateBlock}
      </div>
    </div>
  )
}
