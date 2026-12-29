import { useRef } from 'react';
import type { ConnectionConfig } from '../types';
import { Dialog } from './Dialog';
import { PairDevicePanel } from './PairDevicePanel';
import { DevicesPanel, SharePanel } from './SharePanel';

interface ConnectionModalProps {
  config: ConnectionConfig;
  onClose: () => void;
  onSecret: (secret: string) => void;
}

export function ConnectionModal({ config, onClose, onSecret }: ConnectionModalProps) {
  const ref = useRef<HTMLDialogElement | null>(null);

  return (
    <Dialog ref={ref} id="settings-title" title="Configuración" onClose={onClose}>
      {config.mode === 'demo' ? (
        <p className="mt-4 text-[1.0625rem]">
          Estás viendo datos inventados. Para ver los tuyos, escribe la dirección de tu servidor en NIVELA_URL, dentro de
          web/.env.
        </p>
      ) : (
        <>
          {!config.shareToken && <PairDevicePanel source={config} onSecret={onSecret} />}
          {!config.shareToken && <SharePanel source={config} onSecret={onSecret} />}
          <DevicesPanel source={config} />
        </>
      )}
    </Dialog>
  );
}
