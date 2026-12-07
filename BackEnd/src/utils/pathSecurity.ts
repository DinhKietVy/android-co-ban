import path from 'path';
import { AuthRequest } from '../types';

const BLOCKED_EXECUTABLE_EXTENSIONS = new Set([
  '.exe', '.bat', '.cmd', '.sh', '.php', '.jsp',
  '.asp', '.aspx', '.msi', '.vbs', '.ps1', '.pif',
  '.scr', '.com', '.jar'
]);

/**
 * Validates username to prevent path traversal while still permitting email-based Google accounts.
 */
export const isValidUsername = (username: unknown): username is string => {
  if (typeof username !== 'string') return false;
  const trimmed = username.trim();
  if (!trimmed || trimmed === '.' || trimmed === '..' || trimmed.includes('..')) {
    return false;
  }
  if (/[\/\\\0]/.test(trimmed)) {
    return false;
  }
  return /^[a-zA-Z0-9_.@+\-]+$/.test(trimmed);
};

/**
 * Resolves a user's root directory and verifies strict containment inside baseDir.
 */
export const resolveSafeUserRoot = (baseDir: string, username: unknown): string | null => {
  if (!isValidUsername(username)) return null;
  const resolvedBase = path.resolve(baseDir);
  const userRoot = path.resolve(resolvedBase, username);
  if (!userRoot.startsWith(resolvedBase + path.sep)) {
    return null;
  }
  return userRoot;
};

/**
 * Resolves a relative path inside userRoot and verifies strict containment (no sibling prefix bypass or null bytes).
 */
export const resolveSafeChildPath = (userRoot: string, relativePath: unknown): string | null => {
  if (typeof relativePath !== 'string') return null;
  if (relativePath.includes('\0')) return null;
  const resolvedRoot = path.resolve(userRoot);
  const candidate = path.resolve(resolvedRoot, relativePath);
  if (candidate !== resolvedRoot && !candidate.startsWith(resolvedRoot + path.sep)) {
    return null;
  }
  return candidate;
};

/**
 * Sanitizes an uploaded or renamed filename to strip path traversal, null bytes, and OS special chars.
 */
export const sanitizeFileName = (rawName: unknown): string => {
  const base = path.basename(String(rawName || '').replace(/\\/g, '/'));
  const cleaned = base
    .replace(/[\x00-\x1f\x7f<>:"/\\|?*]/g, '_')
    .trim();
  if (!cleaned || cleaned === '.' || cleaned === '..') {
    return `file_${Date.now()}`;
  }
  return cleaned;
};

/**
 * Rejects dangerous executable/script extensions on upload.
 */
export const isBlockedExecutable = (fileName: unknown): boolean => {
  const ext = path.extname(String(fileName || '').trim()).toLowerCase();
  return ext.length > 0 && BLOCKED_EXECUTABLE_EXTENSIONS.has(ext);
};

/**
 * Extracts authenticated username from JWT req.user and optionally verifies it matches a claimed username.
 */
export const getAuthenticatedUsername = (req: AuthRequest): string | null => {
  const account = req.user?.account;
  return isValidUsername(account) ? account : null;
};

export const isAuthorizedOwner = (authUsername: string, claimedUsername: unknown): boolean => {
  if (claimedUsername === undefined || claimedUsername === null || String(claimedUsername).trim() === '') {
    return true;
  }
  return String(claimedUsername).trim().toLowerCase() === authUsername.toLowerCase();
};
