import type { SensorArtId } from '../components/SensorArt';

/** Resumen por marca para la portada. El detalle está en SensorExplorer. */
export const SENSOR_BRANDS: { art: SensorArtId; name: string; models: string; soon?: boolean }[] = [
  { art: 'aidex', name: 'AiDEX / LinX', models: 'X, Lumi, Smart' },
  { art: 'libre', name: 'FreeStyle Libre', models: '2, 2 Plus, 3, 3 Plus' },
  { art: 'dexcom', name: 'Dexcom', models: 'G7, ONE+' },
  { art: 'sibionics', name: 'Sibionics', models: 'GS1, GS2, GS3' },
  { art: 'accuchek', name: 'Accu-Chek', models: 'SmartGuide' },
  { art: 'caresens', name: 'CareSens', models: 'Air' },
  { art: 'ican', name: 'Sinocare', models: 'iCan', soon: true },
  { art: 'anytime', name: 'Yuwell', models: 'Anytime', soon: true },
  { art: 'medtrum', name: 'Medtrum', models: 'TouchCare Nano', soon: true },
  { art: 'ottai', name: 'Ottai / SyAi', models: 'M8, X1', soon: true },
  { art: 'glutec', name: 'Glutec', models: 'MQ', soon: true },
];
