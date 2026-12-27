export function Wordmark() {
  return (
    <div className="wordmark">
      <svg
        aria-hidden="true"
        viewBox="0 0 42 46"
        width="38"
        height="42"
        fill="currentColor"
      >
        <path d="M21 15C9 9 0 18 2 29c1 10 11 17 19 13 9 4 17-3 19-13 2-11-8-20-19-14Z" />
        <path d="M21 12c0-7 6-12 15-12-1 7-6 13-15 12Z" />
        <path
          stroke="#fffdf8"
          fill="none"
          strokeLinecap="round"
          strokeWidth="3"
          d="M13 21c-3 2-4 5-3 8"
        />
      </svg>
      ritoma
    </div>
  );
}

export function StillLife() {
  return (
    <div className="art" aria-hidden="true">
      <svg viewBox="0 0 660 760" fill="none">
        <defs>
          <linearGradient
            id="pear"
            x1="140"
            y1="322"
            x2="387"
            y2="487"
            gradientUnits="userSpaceOnUse"
          >
            <stop stopColor="#ffde68" />
            <stop offset="1" stopColor="#ffb535" />
          </linearGradient>
          <linearGradient id="cherry" x2="1" y2="1">
            <stop stopColor="#ff6a70" />
            <stop offset="1" stopColor="#dc3454" />
          </linearGradient>
          <path
            id="berry"
            d="M0-51C27-68 64-50 67-8 71 33 33 62 0 58-31 63-66 37-66-4-66-51-26-69 0-51"
          />
          <g
            id="speckles"
            stroke="#a4632b"
            strokeLinecap="round"
            strokeWidth="4"
          >
            <path d="M0 0h.5m18 18h.5m5-36h.5m22 13h.5m-13 42h.5m29 19h.5m-8-32h.5m38 20h.5m-15-36h.5" />
          </g>
        </defs>
        <ellipse cx="332" cy="521" rx="286" ry="113" fill="#bcb5ec" />
        <ellipse cx="332" cy="504" rx="285" ry="113" fill="#fffdf8" />
        <ellipse cx="332" cy="508" rx="232" ry="79" fill="#efe9e9" />
        <ellipse cx="281" cy="497" rx="165" ry="62" fill="#cac0cf" />
        <path
          d="M293 211c-8-40 6-81 41-115"
          stroke="#472844"
          strokeWidth="15"
          strokeLinecap="round"
        />
        <path
          d="M293 167C193 191 152 119 130 75c90-12 159 14 163 92Z"
          fill="#296b51"
        />
        <path
          d="M187 102q71 29 107 65"
          stroke="#84ae5e"
          strokeWidth="4"
          strokeLinecap="round"
        />
        <path
          d="M292 194c94 0 57 86 119 174 73 105-18 205-144 182-90 12-155-30-153-106 2-76 64-107 83-167 15-44 39-83 95-83Z"
          fill="url(#pear)"
        />
        <path
          d="M399 348c12 30 18 98-30 143-43 41-129 66-197 38 29 21 68 26 95 21 124 23 217-76 144-182Z"
          fill="#ee883c"
        />
        <path
          d="M265 238c-26 13-29 40-40 60m-17 33-9 12"
          stroke="#fff1a7"
          strokeWidth="17"
          strokeLinecap="round"
        />
        <g opacity=".6">
          <use href="#speckles" x="170" y="431" />
          <use href="#speckles" transform="translate(345 327) rotate(103)" />
          <use
            href="#speckles"
            transform="translate(248 385) rotate(-23) scale(.8)"
          />
          <use href="#speckles" transform="translate(265 464) rotate(-25)" />
        </g>
        <ellipse cx="434" cy="542" rx="129" ry="40" fill="#ac96b2" />
        <use
          href="#berry"
          transform="translate(502 479) rotate(15)"
          fill="#b72c58"
        />
        <use
          href="#berry"
          transform="translate(388 506) rotate(-18) scale(1.09)"
          fill="url(#cherry)"
        />
        <path
          d="M366 451c27-93 111-135 171-192-14 40-26 94-21 167"
          stroke="#472844"
          strokeWidth="9"
          strokeLinecap="round"
        />
        <path
          d="M531 271c2-60-42-90-119-85 21 54 54 91 119 85Z"
          fill="#669848"
        />
        <path
          d="M460 211q47 26 70 60"
          stroke="#316249"
          strokeLinecap="round"
          strokeWidth="4"
        />
        <path
          d="M338 487q2-9 10-14m113-13q5-13 17-16"
          stroke="#ffb1a3"
          strokeWidth="13"
          strokeLinecap="round"
        />
      </svg>
    </div>
  );
}
