/**
 * expo-router: report every route change as a screen.
 *
 *   import { useMarketingBaseScreens } from '@marketingbase/react-native/expo-router';
 *   export default function RootLayout() { useMarketingBaseScreens(); ... }
 *
 * Reports the route PATTERN (/products/[id]), never the filled-in path, so screens group
 * together and no id or personal data reaches analytics.
 */
import { useEffect, useRef } from 'react';
// eslint-disable-next-line import/no-unresolved
import { useSegments } from 'expo-router';

import { MarketingBase } from './index';

/** ['(tabs)', 'products', '[id]'] → { name: 'Product', path: '/products/[id]' }. */
export function screenFromSegments(segments: readonly string[]): { name: string; path: string } {
  const visible = segments.filter((s) => s && !(s.startsWith('(') && s.endsWith(')')) && s !== 'index');
  const path = '/' + visible.join('/');
  const last = [...visible].reverse().find((s) => !s.startsWith('['));
  const words = (last || 'home').replace(/[-_]+/g, ' ').trim();
  const name = words.charAt(0).toUpperCase() + words.slice(1);
  return { name, path };
}

export interface ScreenOptions {
  /** Route patterns that are not screens a person sees, e.g. ['/'] when the index route only
   * redirects. They are skipped, and the next screen's previous screen is the one before. */
  ignore?: readonly string[];
}

export function useMarketingBaseScreens(options: ScreenOptions = {}) {
  const segments = useSegments();
  const last = useRef('');
  const ignore = options.ignore || [];
  useEffect(() => {
    const { name, path } = screenFromSegments(segments as unknown as string[]);
    if (path === last.current) return;
    last.current = path;
    if (ignore.includes(path)) return;
    MarketingBase.screen(name, path);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [segments]);
}
