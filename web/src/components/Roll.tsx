import { useEffect, useRef } from 'react';

/**
 * Cifra cuyos dígitos entran desde abajo si subió y desde arriba si bajó. Nunca muestra
 * valores intermedios: contar de 112 a 180 enseñaría lecturas que no existieron.
 */
export function Roll({ value }: { value: string }) {
  const prev = useRef(value);
  const rising = parseFloat(value) >= parseFloat(prev.current);
  useEffect(() => {
    prev.current = value;
  }, [value]);
  return (
    <>
      <span className="sr-only">{value}</span>
      <span aria-hidden="true" className="whitespace-pre">
        {[...value].map((ch, i) => (
          <span key={`${i}${ch}`} className={`inline-block ${rising ? 'roll-up' : 'roll-down'}`}>
            {ch}
          </span>
        ))}
      </span>
    </>
  );
}
