import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
import { registerSW } from 'virtual:pwa-register';
import { claimIsolation } from './lib/tts/isolation';

// Inside the Android app the page is served with the isolation headers already,
// and service workers are not needed (everything ships in the app).
const inAndroidApp = typeof (window as unknown as { Native?: unknown }).Native !== 'undefined';
if (!inAndroidApp) {
  registerSW({ immediate: true });
  // Costs one reload on the first visit and buys multi-core speech generation
  // for every visit after it.
  claimIsolation();
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>
);
