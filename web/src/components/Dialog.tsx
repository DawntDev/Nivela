import { useEffect, type ReactNode, type RefObject } from 'react';
import { X } from 'lucide-react';

interface DialogProps {
  /** Para cerrarlo desde fuera con `ref.current?.close()`. */
  ref: RefObject<HTMLDialogElement | null>;
  id: string;
  title: string;
  onClose: () => void;
  children: ReactNode;
}

/** Diálogo nativo: foco atrapado, Escape, tocar fuera y foco de vuelta al botón que lo abrió. */
export function Dialog({ ref, id, title, onClose, children }: DialogProps) {
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    if (!el.open) {
      // El foco entra en la opción elegida, no en el botón de cerrar
      el.querySelector('input:checked')?.setAttribute('autofocus', '');
      el.showModal();
    }
    if ('closedBy' in HTMLDialogElement.prototype) return;
    // Safari aún no cierra al tocar fuera (closedby)
    const outside = (e: PointerEvent) => {
      const r = el.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    let pressed = false;
    const down = (e: PointerEvent) => {
      pressed = outside(e);
    };
    const up = (e: PointerEvent) => {
      if (pressed && outside(e)) el.close();
    };
    el.addEventListener('pointerdown', down);
    el.addEventListener('pointerup', up);
    return () => {
      el.removeEventListener('pointerdown', down);
      el.removeEventListener('pointerup', up);
    };
  }, [ref]);

  return (
    <dialog
      ref={ref}
      onClose={(e) => {
        // Se desmonta al terminar la salida, no antes
        const running = e.currentTarget.getAnimations().map((a) => a.finished);
        void Promise.allSettled(running).then(onClose);
      }}
      {...{ closedby: 'any' }}
      aria-labelledby={id}
      className="m-auto w-[calc(100%-2rem)] max-w-xl rounded-[36px] p-0"
      style={{ backgroundColor: 'var(--surface)', color: 'var(--ink)' }}
    >
      <div className="p-[20px] sm:p-[36px]">
        <div className="flex items-start justify-between gap-4">
          <h1 id={id} className="font-display min-w-0 text-[min(1.875rem,9.4vw)] font-semibold tracking-tight">
            {title}
          </h1>
          <button
            type="button"
            onClick={() => ref.current?.close()}
            aria-label="Cerrar"
            className="-mr-2 -mt-1 flex min-h-11 min-w-11 shrink-0 items-center justify-center rounded-full"
          >
            <X className="h-6 w-6" />
          </button>
        </div>
        {children}
      </div>
    </dialog>
  );
}
