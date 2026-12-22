/**
 * What a deep link carries: an ad click id and UTMs (SPEC.md → Attribution).
 * Same keys, order and 30-day life as the website loader's lc_click_v1.
 */

export const CLICK_PARAMS = [
  'gclid', 'gbraid', 'wbraid', 'fbclid', 'ttclid', 'msclkid', 'li_fat_id', 'li_click_id',
  'liclid', 'epik', 'pinclid', 'pclid', 'twclid', 'sccid', 'rdt_cid',
] as const;

export const UTM_PARAMS = ['utm_source', 'utm_medium', 'utm_campaign', 'utm_term', 'utm_content'] as const;

export const ATTRIBUTION_DAYS = 30;

export interface StoredClick {
  click_id?: string;
  click_src?: string;
  utm_source?: string;
  utm_medium?: string;
  utm_campaign?: string;
  utm_term?: string;
  utm_content?: string;
  landing_url: string;
  ts: number;
}

export interface ParsedLink {
  path: string;
  /** Only the attribution parameters, in their original spelling, for the app_open url. */
  query: string;
  click: Omit<StoredClick, 'landing_url' | 'ts'>;
}

function decode(value: string): string {
  try {
    return decodeURIComponent(value.replace(/\+/g, ' '));
  } catch {
    return value;
  }
}

/**
 * Split a deep link without relying on URL (React Native's is incomplete). Returns null when
 * the link carries no click id and no UTM: such a link changes nothing.
 */
export function parseDeepLink(url: string): ParsedLink | null {
  if (!url || typeof url !== 'string') return null;
  const hashAt = url.indexOf('#');
  const noHash = hashAt >= 0 ? url.slice(0, hashAt) : url;
  const qAt = noHash.indexOf('?');
  const beforeQuery = qAt >= 0 ? noHash.slice(0, qAt) : noHash;
  const rawQuery = qAt >= 0 ? noHash.slice(qAt + 1) : '';

  // Path: after scheme://host for http(s) links, after scheme:// for custom schemes
  // (myapp://products/42 → /products/42).
  let path = '/';
  const schemeAt = beforeQuery.indexOf('://');
  if (schemeAt >= 0) {
    const scheme = beforeQuery.slice(0, schemeAt).toLowerCase();
    const rest = beforeQuery.slice(schemeAt + 3);
    if (scheme === 'http' || scheme === 'https') {
      const slash = rest.indexOf('/');
      path = slash >= 0 ? rest.slice(slash) : '/';
    } else {
      path = '/' + rest.replace(/^\/+/, '');
    }
  } else if (beforeQuery.startsWith('/')) {
    path = beforeQuery;
  }
  if (!path) path = '/';

  const pairs = rawQuery ? rawQuery.split('&') : [];
  const kept: string[] = [];
  const byLower: Record<string, string> = {};
  for (const pair of pairs) {
    if (!pair) continue;
    const eq = pair.indexOf('=');
    const rawKey = eq >= 0 ? pair.slice(0, eq) : pair;
    const rawVal = eq >= 0 ? pair.slice(eq + 1) : '';
    const key = decode(rawKey);
    const lower = key.toLowerCase();
    const value = decode(rawVal).trim();
    if (!value) continue;
    const isClick = (CLICK_PARAMS as readonly string[]).includes(lower);
    const isUtm = (UTM_PARAMS as readonly string[]).includes(lower);
    if (!isClick && !isUtm) continue;
    if (!(lower in byLower)) {
      byLower[lower] = value.slice(0, 500);
      kept.push(pair);
    }
  }

  const click: ParsedLink['click'] = {};
  for (const name of CLICK_PARAMS) {
    if (byLower[name]) {
      click.click_id = byLower[name];
      click.click_src = name;
      break;
    }
  }
  for (const name of UTM_PARAMS) {
    if (byLower[name]) click[name] = byLower[name];
  }
  if (!click.click_id && !UTM_PARAMS.some((n) => click[n])) return null;
  return { path, query: kept.join('&'), click };
}

/** The stored click's keys for an event's params, or {} once it has expired. */
export function attributionParams(stored: StoredClick | null, now: number): Record<string, string> {
  if (!stored || now - stored.ts > ATTRIBUTION_DAYS * 86400000) return {};
  const out: Record<string, string> = {};
  if (stored.click_id) out.click_id = stored.click_id;
  if (stored.click_src) out.click_src = stored.click_src;
  for (const name of UTM_PARAMS) {
    const v = stored[name];
    if (v) out[name] = v;
  }
  if (stored.landing_url) out.landing_url = stored.landing_url;
  return out;
}
