type EssersTruckSvgProps = {
  className?: string
  showTrailer?: boolean
}

/**
 * Minimal H.Essers semi-truck SVG styled with CSS theme variables so it adapts
 * cleanly to both light and dark mode.
 */
export function EssersTruckSvg({ className = 'h-14 w-36', showTrailer = true }: Readonly<EssersTruckSvgProps>) {
  return (
    <svg
      viewBox={showTrailer ? '0 0 156 60' : '82 6 72 52'}
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
      className={className}
    >
      <g className="truck-chassis">
        {showTrailer ? (
          <g>
            {/* H.Essers Red Trailer */}
            <rect x="6" y="10" width="84" height="32" rx="3" fill="var(--color-red)" />
            {/* Crisp white livery stripe */}
            <rect x="6" y="34" width="84" height="3" fill="#ffffff" fillOpacity="0.9" />
            {/* Subtle H.ESSERS trailer branding */}
            <text
              x="48"
              y="27"
              textAnchor="middle"
              fill="#ffffff"
              fontFamily="Montserrat, sans-serif"
              fontWeight="800"
              fontSize="10.5"
              letterSpacing="0.9"
            >
              H.ESSERS
            </text>
            {/* Trailer underframe & coupling */}
            <rect x="14" y="42" width="76" height="4" rx="1" fill="var(--color-anthracite)" />
            <rect x="88" y="37" width="9" height="4" rx="1" fill="var(--color-anthracite)" />
          </g>
        ) : (
          /* Fifth-wheel hitch connecting tractor cab directly to the webpage cargo */
          <g>
            <rect x="83" y="35" width="15" height="6" rx="1.5" fill="var(--color-anthracite)" />
            <rect x="86" y="31" width="9" height="5" rx="1" fill="var(--color-red)" />
          </g>
        )}

        {/* Tractor Cab */}
        <path
          d="M96 16C96 14.3431 97.3431 13 99 13H125C128.5 13 131.5 14.8 133.5 17.8L142 29.5C143.3 31.2 144 33.3 144 35.5V43C144 44.6569 142.657 46 141 46H96V16Z"
          fill="var(--color-surface)"
          stroke="var(--color-anthracite)"
          strokeWidth="2"
        />
        {/* Red H.Essers cab roof & side accent */}
        <path
          d="M97 16C97 14.8954 97.8954 14 99 14H125C127.6 14 129.8 15.1 131.4 17H97V16Z"
          fill="var(--color-red)"
        />
        <rect x="97" y="35" width="46" height="4" fill="var(--color-red)" />

        {/* Cab Windshield */}
        <path
          d="M114 19H125.5C127.2 19 128.8 19.9 129.8 21.3L135.2 29H114V19Z"
          fill="var(--color-anthracite)"
          fillOpacity="0.88"
        />
        {/* Headlight */}
        <rect x="141" y="37" width="4" height="4" rx="1" fill="#fbbf24" />
        {/* Front Bumper */}
        <rect x="139" y="43" width="8" height="3.5" rx="1.5" fill="var(--color-anthracite)" />
      </g>

      {/* Trailer Wheels */}
      {showTrailer && (
        <>
          <g className="truck-wheel" style={{ transformOrigin: '26px 47px' }}>
            <circle cx="26" cy="47" r="7.5" fill="var(--color-anthracite)" />
            <circle cx="26" cy="47" r="3.4" fill="var(--color-line-grey)" />
            <line x1="26" y1="43.5" x2="26" y2="50.5" stroke="var(--color-anthracite)" strokeWidth="1.4" />
            <line x1="22.5" y1="47" x2="29.5" y2="47" stroke="var(--color-anthracite)" strokeWidth="1.4" />
          </g>
          <g className="truck-wheel" style={{ transformOrigin: '45px 47px' }}>
            <circle cx="45" cy="47" r="7.5" fill="var(--color-anthracite)" />
            <circle cx="45" cy="47" r="3.4" fill="var(--color-line-grey)" />
            <line x1="45" y1="43.5" x2="45" y2="50.5" stroke="var(--color-anthracite)" strokeWidth="1.4" />
            <line x1="41.5" y1="47" x2="48.5" y2="47" stroke="var(--color-anthracite)" strokeWidth="1.4" />
          </g>
        </>
      )}

      {/* Cab Rear Drive Wheel */}
      <g className="truck-wheel" style={{ transformOrigin: '106px 47px' }}>
        <circle cx="106" cy="47" r="7.5" fill="var(--color-anthracite)" />
        <circle cx="106" cy="47" r="3.4" fill="var(--color-line-grey)" />
        <line x1="106" y1="43.5" x2="106" y2="50.5" stroke="var(--color-anthracite)" strokeWidth="1.4" />
        <line x1="102.5" y1="47" x2="109.5" y2="47" stroke="var(--color-anthracite)" strokeWidth="1.4" />
      </g>

      {/* Cab Front Steer Wheel */}
      <g className="truck-wheel" style={{ transformOrigin: '131px 47px' }}>
        <circle cx="131" cy="47" r="7.5" fill="var(--color-anthracite)" />
        <circle cx="131" cy="47" r="3.4" fill="var(--color-line-grey)" />
        <line x1="131" y1="43.5" x2="131" y2="50.5" stroke="var(--color-anthracite)" strokeWidth="1.4" />
        <line x1="127.5" y1="47" x2="134.5" y2="47" stroke="var(--color-anthracite)" strokeWidth="1.4" />
      </g>
    </svg>
  )
}

type TruckLoaderProps = {
  label: string
  size?: 'sm' | 'md'
}

/**
 * H.Essers themed loading indicator showing a red semi-truck cruising over a
 * scrolling road strip. Respects prefers-reduced-motion automatically via CSS.
 */
export default function TruckLoader({ label, size = 'md' }: Readonly<TruckLoaderProps>) {
  const isSmall = size === 'sm'
  return (
    <div data-testid="truck-loader" className={`flex flex-col items-center ${isSmall ? 'gap-2 py-2' : 'gap-3'}`}>
      <div className="relative flex flex-col items-center">
        <EssersTruckSvg className={isSmall ? 'h-10 w-26' : 'h-14 w-36'} />
        <div
          aria-hidden="true"
          className={`relative -mt-1.5 overflow-hidden rounded-full bg-line-grey/70 ${
            isSmall ? 'h-1 w-32' : 'h-1.5 w-44'
          }`}
        >
          <div className="truck-road-track absolute inset-y-0 left-0 flex w-[200%] items-center gap-3">
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
            <span className="h-0.5 w-5 shrink-0 rounded-full bg-grey/60" />
          </div>
        </div>
      </div>
      <p className={`m-0 text-grey ${isSmall ? 'text-[13px]' : 'text-sm'}`}>{label}</p>
    </div>
  )
}
