import { useEffect, useState, type ReactNode } from 'react'
import { consumeJustLoggedIn, prefersReducedMotion } from '../services/loginTransition'

const ENTRANCE_FALLBACK_MS = 2650

type LoginTruckEntranceProps = {
  children: ReactNode
}

function Wheel({ cx, cy }: Readonly<{ cx: number; cy: number }>) {
  return (
    <g className="truck-wheel" style={{ transformOrigin: `${cx}px ${cy}px` }}>
      <circle cx={cx} cy={cy} r="20" fill="var(--color-anthracite)" />
      <circle cx={cx} cy={cy} r="13" fill="var(--color-grey)" />
      <circle cx={cx} cy={cy} r="8" fill="var(--color-line-grey)" />
      <circle cx={cx} cy={cy} r="3" fill="var(--color-anthracite)" />
      <line x1={cx} y1={cy - 8} x2={cx} y2={cy + 8} stroke="var(--color-anthracite)" strokeWidth="2.2" />
      <line x1={cx - 8} y1={cy} x2={cx + 8} y2={cy} stroke="var(--color-anthracite)" strokeWidth="2.2" />
    </g>
  )
}

/**
 * Full-scale H.Essers European semi-truck SVG whose open-side trailer literally
 * carries a miniature version of the H.Essers Mapping Engine webpage.
 * Everything shares a single coordinate system so the trailer, cab, roof wind
 * deflector, hitch, and all 4 wheels align pixel-perfectly on every screen.
 */
function EssersDeliveryRigSvg() {
  return (
    <svg
      viewBox="0 0 640 245"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
      className="h-auto w-[min(86vw,700px)] drop-shadow-[0_24px_38px_rgba(0,0,0,0.22)]"
    >
      {/* Trailer + Webpage Load (stays & expands into the real page) */}
      <g className="login-trailer-group">
        <g className="truck-chassis">
          {/* Outer H.Essers Red Trailer Box */}
          <rect x="16" y="18" width="424" height="178" rx="10" fill="var(--color-red)" />
          {/* Trailer top brand header */}
          <text
            x="34"
            y="38"
            fill="#ffffff"
            fontFamily="Montserrat, sans-serif"
            fontWeight="800"
            fontSize="13"
            letterSpacing="1.4"
          >
            H.ESSERS
          </text>
          <text
            x="422"
            y="37"
            textAnchor="end"
            fill="#ffffff"
            fillOpacity="0.82"
            fontFamily="Inter, sans-serif"
            fontWeight="600"
            fontSize="10"
            letterSpacing="0.8"
          >
            AI MAPPING ENGINE
          </text>

          {/* Miniature Webpage Cargo inside the trailer */}
          <g>
            <rect x="24" y="46" width="408" height="136" rx="6" fill="var(--color-background)" />
            {/* Mini Red Sidebar */}
            <rect x="24" y="46" width="70" height="136" rx="6" fill="var(--color-red)" />
            <rect x="86" y="46" width="8" height="136" fill="var(--color-red)" />
            <rect x="34" y="58" width="28" height="16" rx="3" fill="#ffffff" fillOpacity="0.9" />
            <rect x="34" y="86" width="50" height="10" rx="4" fill="#ffffff" fillOpacity="0.28" />
            <rect x="34" y="102" width="44" height="8" rx="4" fill="#ffffff" fillOpacity="0.18" />
            <circle cx="42" cy="166" r="7" fill="#ffffff" fillOpacity="0.85" />
            <rect x="54" y="162" width="28" height="4" rx="2" fill="#ffffff" fillOpacity="0.7" />
            <rect x="54" y="169" width="20" height="3" rx="1.5" fill="#ffffff" fillOpacity="0.45" />

            {/* Mini Main Content: Page title + Upload card + Proposals table */}
            <rect x="108" y="57" width="68" height="9" rx="3" fill="var(--color-anthracite)" fillOpacity="0.85" />
            <rect x="108" y="70" width="150" height="4.5" rx="2" fill="var(--color-grey)" fillOpacity="0.55" />

            {/* Mini Upload Card */}
            <rect x="108" y="82" width="310" height="40" rx="6" fill="var(--color-surface)" stroke="var(--color-line-grey)" strokeWidth="1.5" />
            <rect x="118" y="90" width="64" height="6" rx="2" fill="var(--color-anthracite)" fillOpacity="0.7" />
            <rect x="118" y="102" width="80" height="11" rx="3" fill="var(--color-background)" stroke="var(--color-line-grey)" strokeWidth="1" />
            <rect x="210" y="89" width="144" height="26" rx="4" fill="var(--color-background)" stroke="var(--color-mid-grey)" strokeWidth="1" strokeDasharray="3 3" />
            <rect x="366" y="98" width="42" height="16" rx="4" fill="var(--color-anthracite)" />

            {/* Mini Proposals Table */}
            <rect x="108" y="129" width="310" height="45" rx="6" fill="var(--color-surface)" stroke="var(--color-line-grey)" strokeWidth="1.5" />
            <rect x="108" y="129" width="310" height="12" rx="5" fill="var(--color-background)" />
            <rect x="118" y="148" width="52" height="5" rx="2" fill="var(--color-anthracite)" fillOpacity="0.7" />
            <rect x="210" y="147" width="44" height="7" rx="3.5" fill="var(--color-anthracite)" />
            <rect x="368" y="146" width="38" height="9" rx="3" fill="var(--color-background)" stroke="var(--color-line-grey)" strokeWidth="1" />
            <rect x="118" y="162" width="66" height="5" rx="2" fill="var(--color-anthracite)" fillOpacity="0.65" />
            <rect x="210" y="161" width="54" height="7" rx="3.5" fill="var(--color-mid-grey)" />
            <rect x="368" y="160" width="38" height="9" rx="3" fill="var(--color-background)" stroke="var(--color-line-grey)" strokeWidth="1" />
          </g>

          {/* Steel Trailer Chassis Underframe & Side Guard */}
          <rect x="24" y="196" width="416" height="12" rx="3" fill="var(--color-anthracite)" />
          <rect x="150" y="200" width="230" height="6" rx="2" fill="var(--color-line-grey)" fillOpacity="0.85" />
        </g>

        {/* Rear Tandem Trailer Wheels */}
        <Wheel cx={74} cy={214} />
        <Wheel cx={124} cy={214} />
      </g>

      {/* European Cab-Over Tractor Unit (uncouples & drives off right) */}
      <g className="login-cab-group">
        <g className="truck-chassis">
          {/* Fifth-Wheel Coupling / Hitch */}
          <rect x="436" y="182" width="36" height="16" rx="3" fill="var(--color-anthracite)" />
          <rect x="444" y="175" width="22" height="9" rx="2" fill="var(--color-red)" />

          {/* Aerodynamic Roof Wind Deflector bridging up to trailer height */}
          <path
            d="M466 30C466 24 470 20 476 20H506C532 20 554 34 568 58L572 64H466V30Z"
            fill="var(--color-red)"
          />

          {/* Main Tractor Cab Body */}
          <path
            d="M466 62H568C580 62 590 69 596 80L618 124C622 132 624 140 624 149V198C624 203.5 619.5 208 614 208H466V62Z"
            fill="var(--color-surface)"
            stroke="var(--color-anthracite)"
            strokeWidth="3.5"
          />

          {/* H.Essers Red Lower Livery Stripe on Cab */}
          <path d="M468 156H622V178H468V156Z" fill="var(--color-red)" />
          <rect x="468" y="64" width="102" height="10" fill="var(--color-red)" />

          {/* Windshield & Side Window */}
          <path
            d="M538 78H574C582 78 589 83 593 90L608 120H538V78Z"
            fill="var(--color-anthracite)"
            fillOpacity="0.88"
          />
          {/* Windshield glass reflection */}
          <path d="M554 83H566L554 115H544L554 83Z" fill="#ffffff" fillOpacity="0.18" />
          {/* Side cab window */}
          <rect x="484" y="82" width="42" height="36" rx="4" fill="var(--color-anthracite)" fillOpacity="0.88" />
          {/* Side Mirror */}
          <rect x="606" y="92" width="8" height="22" rx="3" fill="var(--color-anthracite)" />
          <line x1="598" y1="98" x2="606" y2="98" stroke="var(--color-anthracite)" strokeWidth="3" />

          {/* Front Grille Slats */}
          <rect x="594" y="132" width="24" height="3.5" rx="1.5" fill="var(--color-anthracite)" />
          <rect x="594" y="140" width="24" height="3.5" rx="1.5" fill="var(--color-anthracite)" />
          <rect x="594" y="148" width="24" height="3.5" rx="1.5" fill="var(--color-anthracite)" />

          {/* Headlight & Front Bumper */}
          <rect x="610" y="182" width="14" height="10" rx="3" fill="#fbbf24" stroke="var(--color-anthracite)" strokeWidth="1.5" />
          <rect x="606" y="196" width="24" height="12" rx="4" fill="var(--color-anthracite)" />
        </g>

        {/* Tractor Rear Drive Wheel & Front Steer Wheel (exact same baseline cy=214) */}
        <Wheel cx={496} cy={214} />
        <Wheel cx={582} cy={214} />
      </g>
    </svg>
  )
}

/**
 * One-time post-login entrance: a unified H.Essers semi-truck drives into the
 * center of the screen carrying the Mapping Engine webpage in its trailer,
 * brakes gently, uncouples its tractor cab off to the right, and reveals the
 * live full-screen application.
 */
export default function LoginTruckEntrance({ children }: Readonly<LoginTruckEntranceProps>) {
  const [isAnimating, setIsAnimating] = useState<boolean>(() => {
    if (prefersReducedMotion()) {
      consumeJustLoggedIn()
      return false
    }
    return consumeJustLoggedIn()
  })

  useEffect(() => {
    if (!isAnimating) {
      return
    }
    const timer = window.setTimeout(() => {
      setIsAnimating(false)
    }, ENTRANCE_FALLBACK_MS)
    return () => window.clearTimeout(timer)
  }, [isAnimating])

  if (!isAnimating) {
    return <>{children}</>
  }

  return (
    <div data-testid="login-truck-entrance" className="relative min-h-screen overflow-hidden bg-background">
      {/* Live app mounts once and reveals cleanly as the truck delivers it */}
      <div className="login-app-reveal min-h-screen">{children}</div>

      {/* Centered H.Essers semi-truck stage (no road) */}
      <div
        aria-hidden="true"
        className="login-stage-overlay pointer-events-none fixed inset-0 z-50 flex items-center justify-center bg-background"
      >
        <div
          className="login-truck-tractor"
          onAnimationEnd={(event) => {
            if (event.target === event.currentTarget) {
              setIsAnimating(false)
            }
          }}
        >
          <EssersDeliveryRigSvg />
        </div>
      </div>
    </div>
  )
}
