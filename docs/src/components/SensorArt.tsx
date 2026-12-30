import { type ReactNode, useId } from 'react';

/**
 * Dibujos propios de cada sensor, con su forma y proporciones reales. Van en SVG para que pesen
 * poco y se vean nítidos a cualquier tamaño.
 */
export type SensorArtId =
  | 'aidex'
  | 'libre'
  | 'dexcom'
  | 'sibionics'
  | 'accuchek'
  | 'caresens'
  | 'ican'
  | 'anytime'
  | 'medtrum'
  | 'ottai'
  | 'glutec';

/** Una pieza de plástico: canto en sombra, cara iluminada desde arriba y filo de luz. */
function Shell({ shape, lift = 3.5, tone = 'white' }: { shape: (fill: string, extra?: object) => ReactNode; lift?: number; tone?: 'white' | 'gray' }) {
  const id = useId().replace(/:/g, '');
  const [top, bottom, side] = tone === 'white' ? ['#ffffff', '#dfe4f2', '#a9b3d0'] : ['#c3c9d8', '#8f97ad', '#646c85'];
  return (
    <>
      <defs>
        <linearGradient id={`f${id}`} x1="0.2" y1="0" x2="0.75" y2="1">
          <stop offset="0" stopColor={top} />
          <stop offset="0.55" stopColor={top} />
          <stop offset="1" stopColor={bottom} />
        </linearGradient>
        <linearGradient id={`e${id}`} x1="0" y1="0" x2="0" y2="1">
          <stop offset="0" stopColor="#ffffff" />
          <stop offset="0.6" stopColor="#ffffff" stopOpacity="0" />
        </linearGradient>
      </defs>
      <g transform={`translate(0 ${lift})`}>{shape(side)}</g>
      {shape(`url(#f${id})`)}
      {shape('none', { stroke: `url(#e${id})`, strokeWidth: 1.4 })}
    </>
  );
}

const INK = '#1a2140';

const ART: Record<SensorArtId, ReactNode> = {
  // Disco blanco con la ventana de la electrónica cerca del borde
  aidex: (
    <>
      <Shell shape={(fill, x) => <circle cx="50" cy="48" r="33" fill={fill} {...x} />} />
      <circle cx="52" cy="32" r="8.6" fill="#c6cde0" />
      <circle cx="52" cy="32" r="7.4" fill={INK} />
      <rect x="48.4" y="27.4" width="7.2" height="9.4" rx="1.6" fill="#4d587f" />
      <path d="M46.4 29.4a6.6 6.6 0 0 1 4.4-3.6" fill="none" stroke="#fff" strokeOpacity="0.55" strokeWidth="1" strokeLinecap="round" />
    </>
  ),
  // Disco blanco liso con el orificio del aplicador al centro
  libre: (
    <>
      <Shell shape={(fill, x) => <circle cx="50" cy="48" r="33" fill={fill} {...x} />} />
      <circle cx="50" cy="48" r="23" fill="none" stroke="#d3d9ea" strokeWidth="0.9" />
      <circle cx="50" cy="48" r="5.4" fill="#c9d0e3" />
      <circle cx="50" cy="48.4" r="3.5" fill={INK} />
    </>
  ),
  // Óvalo irregular con reborde alrededor de la tapa
  dexcom: (
    <>
      <Shell
        shape={(fill, x) => (
          <path d="M19 45c0-17 13-27 31-27 19 0 33 11 33 29 0 19-14 31-32 31-19 0-32-14-32-33z" fill={fill} {...x} />
        )}
      />
      <path d="M25 44c0-13 11-20 25-20 16 0 27 9 27 23 0 15-11 24-26 24-16 0-26-12-26-27z" fill="#f4f6fc" stroke="#cfd6e8" strokeWidth="1" />
      <circle cx="37" cy="42" r="3.2" fill={INK} />
      <rect x="35.6" y="50.5" width="2.8" height="5" rx="1.4" fill="#8b95b5" />
    </>
  ),
  // Cápsula alargada con el orificio hacia un extremo
  sibionics: (
    <g transform="rotate(-16 50 50)">
      <Shell shape={(fill, x) => <rect x="13" y="30" width="74" height="37" rx="17" fill={fill} {...x} />} />
      <circle cx="35" cy="48.5" r="6" fill="#c9d0e3" />
      <circle cx="35" cy="48.5" r="4.6" fill={INK} />
      <path d="M32.8 48.5h4.4M35 46.3v4.4" stroke="#8b95b5" strokeWidth="1.1" strokeLinecap="round" />
      <path d="M58 41h16" stroke="#d3d9ea" strokeWidth="1.4" strokeLinecap="round" />
    </g>
  ),
  // Disco grande con un lado recto y el sensor al centro
  accuchek: (
    <>
      <Shell shape={(fill, x) => <path d="M50 15a33 33 0 0 1 27 52c-3 5-6 9-11 11-10 4-22 4-32 0-5-2-8-6-11-11a33 33 0 0 1 27-52z" fill={fill} {...x} />} />
      <circle cx="50" cy="49" r="8" fill="#d3d9ea" />
      <circle cx="50" cy="49" r="5.6" fill="#5c678f" />
      <rect x="47.2" y="47.2" width="5.6" height="3.6" rx="1" fill="#e6eaf6" />
      <circle cx="50" cy="26" r="1.9" fill="#b7c0d8" />
    </>
  ),
  // Cápsula con el disco estriado en un extremo
  caresens: (
    <g transform="rotate(-10 50 50)">
      <Shell shape={(fill, x) => <rect x="12" y="29" width="76" height="39" rx="17" fill={fill} {...x} />} />
      <circle cx="67" cy="48.5" r="12.5" fill="#c3cadd" />
      {[40.5, 43.7, 46.9, 50.1, 53.3, 56.5].map((y) => {
        const half = Math.sqrt(12 ** 2 - (y - 48.5) ** 2);
        return <path key={y} d={`M${67 - half} ${y}h${half * 2}`} stroke="#a4adc8" strokeWidth="1.1" />;
      })}
      <circle cx="67" cy="48.5" r="5.4" fill="#f4f6fc" />
      <circle cx="34" cy="45" r="1.8" fill={INK} />
    </g>
  ),
  // Disco con el módulo en forma de gota
  ican: (
    <>
      <Shell shape={(fill, x) => <circle cx="50" cy="48" r="33" fill={fill} {...x} />} />
      <path d="M50 65c-4 0-6-4-8-9-3-6-6-10-6-16a14 14 0 0 1 28 0c0 6-3 10-6 16-2 5-4 9-8 9z" fill="#e4e8f4" stroke="#aeb7d1" strokeWidth="1.2" />
      <rect x="46.4" y="33.4" width="7.2" height="7.2" rx="1.4" fill="none" stroke={INK} strokeWidth="1.5" />
      <g fill={INK}>
        <circle cx="46" cy="49" r="1.7" />
        <circle cx="54" cy="49" r="1.7" />
        <circle cx="50" cy="56" r="1.7" />
      </g>
    </>
  ),
  // Disco pequeño y abombado
  anytime: (
    <>
      <Shell lift={5} shape={(fill, x) => <circle cx="50" cy="47" r="30" fill={fill} {...x} />} />
      <circle cx="50" cy="47" r="22.5" fill="none" stroke="#d9deec" strokeWidth="1.6" />
      <circle cx="50" cy="35" r="2.4" fill={INK} />
      <path d="M42.5 34v2.6M57.5 34v2.6" stroke="#aeb7d1" strokeWidth="1.5" strokeLinecap="round" />
    </>
  ),
  // Placa rectangular con la pestaña del sensor arriba
  medtrum: (
    <g transform="rotate(9 50 50)">
      <circle cx="50" cy="19" r="7.5" fill="#8b95b5" />
      <Shell shape={(fill, x) => <rect x="28" y="19" width="44" height="62" rx="10" fill={fill} {...x} />} />
      <path d="M41 72h18" stroke="#d3d9ea" strokeWidth="1.6" strokeLinecap="round" />
    </g>
  ),
  // Disco gris con el conector a un lado
  ottai: (
    <>
      <Shell tone="gray" shape={(fill, x) => <circle cx="50" cy="48" r="33" fill={fill} {...x} />} />
      <rect x="55" y="41.5" width="16.5" height="13" rx="4.6" fill="#a7afc4" />
      <rect x="57.6" y="44.6" width="11.4" height="6.8" rx="3.2" fill="#f4f6fc" />
      <rect x="59" y="46" width="8.6" height="4" rx="1.8" fill={INK} />
    </>
  ),
  // Caja redondeada con la tapa partida
  glutec: (
    <>
      <Shell lift={6} shape={(fill, x) => <rect x="16" y="25" width="68" height="46" rx="14" fill={fill} {...x} />} />
      <path d="M71 26v44" stroke="#a4adc8" strokeWidth="1.3" />
      <path d="M16.6 37h11a6.5 6.5 0 0 1 0 13h-11z" fill="#ccd3e5" />
      <rect x="16.6" y="39.4" width="5" height="8.2" fill="#a4adc8" />
    </>
  ),
};

export function SensorArt({ id, className }: { id: SensorArtId; className?: string }) {
  return (
    <svg viewBox="8 8 84 84" className={className} aria-hidden="true" style={{ filter: 'drop-shadow(0 4px 5px rgb(12 20 82 / 0.22))' }}>
      {ART[id]}
    </svg>
  );
}
