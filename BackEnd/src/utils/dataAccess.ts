import path from 'path';
import { Response } from 'express';
import sql from 'mssql';
import { connectDB } from '../config/database';
import { AuthRequest } from '../types';
import {
  getAuthenticatedUsername,
  isAuthorizedOwner,
  isValidUsername,
  resolveSafeChildPath,
  resolveSafeUserRoot,
} from './pathSecurity';

export class DataAccessError extends Error {
  constructor(public readonly status: 400 | 401 | 403, message: string) {
    super(message);
  }
}

export const requireAuthenticatedUsername = (req: AuthRequest): string => {
  const username = getAuthenticatedUsername(req);
  if (!username) {
    throw new DataAccessError(401, 'Không xác định được người dùng từ token');
  }
  return username;
};

// Client identity fields are assertions only. Always use the signed identity
// to select the owner's directory, even when the client supplies a case alias.
export const requireOwnerUsername = (req: AuthRequest, claimedUsername: unknown): string => {
  const username = requireAuthenticatedUsername(req);
  if (!isAuthorizedOwner(username, claimedUsername)) {
    throw new DataAccessError(403, 'Bạn không có quyền thao tác dữ liệu của người dùng khác');
  }
  return username;
};

export const resolveDataFile = (dataRoot: string, ownerUsername: string, filePath: unknown) => {
  const userRootPath = resolveSafeUserRoot(dataRoot, ownerUsername);
  const absoluteFilePath = userRootPath && typeof filePath === 'string'
    ? resolveSafeChildPath(userRootPath, filePath.replace(/\\/g, '/'))
    : null;
  if (!userRootPath || !absoluteFilePath) {
    throw new DataAccessError(403, 'Đường dẫn file không hợp lệ');
  }
  return {
    userRootPath,
    absoluteFilePath,
    normalizedFilePath: path.relative(userRootPath, absoluteFilePath).replace(/\\/g, '/'),
  };
};

// Only these explicit permissions grant access to another user's exact file.
// Neither callerUsername nor caller from the request is an identity source.
export const authorizeFileAccess = async (
  req: AuthRequest,
  dataRoot: string,
  claimedOwner: unknown,
  filePath: unknown,
  requiredPermission: 'READ' | 'WRITE',
) => {
  const callerUsername = requireAuthenticatedUsername(req);
  if (!isValidUsername(claimedOwner)) {
    throw new DataAccessError(400, 'Username không hợp lệ');
  }
  const isOwner = isAuthorizedOwner(callerUsername, claimedOwner);
  let ownerUsername = isOwner ? callerUsername : claimedOwner.trim();
  let file = resolveDataFile(dataRoot, ownerUsername, filePath);
  if (isOwner) {
    return { ...file, ownerUsername, permission: 'OWNER' as const };
  }
  if (!file.normalizedFilePath) {
    throw new DataAccessError(403, 'Không có quyền truy cập thư mục gốc của người dùng khác');
  }

  const pool = await connectDB();
  const result = await pool.request()
    .input('owner', sql.VarChar(255), ownerUsername)
    .input('target', sql.VarChar(255), callerUsername)
    .input('file_path', sql.VarChar(255), file.normalizedFilePath)
    .query(`
      SELECT sf.permission, o.username AS ownerUsername
      FROM share_file sf
      INNER JOIN users o ON sf.owner_id = o.id
      INNER JOIN users t ON sf.target_id = t.id
      WHERE o.username = @owner AND t.username = @target
        AND sf.file_path COLLATE Latin1_General_100_BIN2 = @file_path
    `);
  const share = result.recordset[0];
  // NULL is the legacy READ value used before the permission column migration.
  const permission = share?.permission ?? 'READ';
  if (!share || !['READ', 'WRITE'].includes(permission)
    || (requiredPermission === 'WRITE' && permission !== 'WRITE')) {
    throw new DataAccessError(403, 'Bạn không có quyền thực hiện thao tác này với file được yêu cầu');
  }
  // Use the database's canonical owner name when accessing shared storage.
  if (!isValidUsername(share.ownerUsername)) {
    throw new DataAccessError(403, 'Chủ sở hữu file không hợp lệ');
  }
  ownerUsername = share.ownerUsername;
  file = resolveDataFile(dataRoot, ownerUsername, file.normalizedFilePath);
  return { ...file, ownerUsername, permission: permission as 'READ' | 'WRITE' };
};

export const sendDataError = (res: Response, error: unknown, message = 'Lỗi máy chủ') => {
  if (error instanceof DataAccessError) {
    return res.status(error.status).json({ error: error.message });
  }
  console.error(message, error);
  return res.status(500).json({ error: message });
};
