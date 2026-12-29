/** Pide el secreto del servidor justo donde hace falta. Se guarda en este navegador al funcionar. */
export function SecretField(p: { id: string; value: string; error?: string; onChange: (value: string) => void }) {
  return (
    <div>
      <label htmlFor={p.id} className="block text-[1.0625rem] font-semibold">
        Secreto de tu servidor
      </label>
      <input
        id={p.id}
        type="password"
        autoComplete="off"
        required
        value={p.value}
        aria-invalid={Boolean(p.error)}
        aria-describedby={`${p.id}-help${p.error ? ` ${p.id}-error` : ''}`}
        onChange={(e) => p.onChange(e.target.value)}
        className="field"
      />
      {p.error && (
        <p id={`${p.id}-error`} className="mt-2 text-[0.9375rem] font-semibold">
          {p.error}
        </p>
      )}
      <p id={`${p.id}-help`} className="mt-2 text-[0.9375rem]" style={{ color: 'var(--muted)' }}>
        Es el valor de NIVELA_API_SECRET. Solo se pide una vez y se queda en este navegador.
      </p>
    </div>
  );
}
