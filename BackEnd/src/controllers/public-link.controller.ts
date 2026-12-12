import { Request, Response } from 'express';
import { connectDB } from '../config/database';
import sql from 'mssql';
import { randomUUID } from 'crypto';
import path from 'path';
import fs from 'fs';
import { AuthRequest } from '../types';
import { resolveSafeChildPath, resolveSafeUserRoot } from '../utils/pathSecurity';

const bcrypt = require('bcrypt');
const DATA_DIR = path.resolve(__dirname, '../../data');

let publicLinkSchemaReady = false;

/**
 * Đảm bảo bảng public_links có đủ các cột bảo mật (password_hash, is_one_time, download_count).
 */
const ensurePublicLinkSchema = async (pool: sql.ConnectionPool): Promise<void> => {
    if (publicLinkSchemaReady) return;
    await pool.request().query(`
        IF COL_LENGTH('public_links', 'password_hash') IS NULL
            ALTER TABLE public_links ADD password_hash VARCHAR(255) NULL;
        IF COL_LENGTH('public_links', 'is_one_time') IS NULL
            ALTER TABLE public_links ADD is_one_time BIT NOT NULL DEFAULT 0;
        IF COL_LENGTH('public_links', 'download_count') IS NULL
            ALTER TABLE public_links ADD download_count INT NOT NULL DEFAULT 0;
    `);
    publicLinkSchemaReady = true;
};

// ─── Helpers ─────────────────────────────────────────────────────────────────

/**
 * Tính thời điểm hết hạn từ chuỗi như "1h", "7d", "30d".
 * Trả về null nếu không hết hạn (link vĩnh viễn).
 */
const parseExpiresAt = (expiresIn: string | undefined): Date | null => {
    if (!expiresIn) return null;
    const match = String(expiresIn).match(/^(\d+)([hHdD])$/);
    if (!match) return null;
    const value = parseInt(match[1], 10);
    const unit = match[2].toLowerCase();
    const ms = unit === 'h' ? value * 60 * 60 * 1000 : value * 24 * 60 * 60 * 1000;
    return new Date(Date.now() + ms);
};

/**
 * Kiểm tra link có còn hạn không.
 */
const isLinkExpired = (expiresAt: Date | null): boolean => {
    if (!expiresAt) return false;
    return new Date() > new Date(expiresAt);
};

// ─── Controllers ─────────────────────────────────────────────────────────────

/**
 * POST /api/public-link/create
 * Tạo link chia sẻ công khai cho một file hoặc folder.
 * Yêu cầu xác thực JWT.
 */
export const createPublicLink = async (req: AuthRequest, res: Response): Promise<void> => {
    try {
        const userId = req.user?.id;
        if (!userId) {
            res.status(401).json({ error: 'Khong the xac thuc nguoi dung' });
            return;
        }

        const { filePath, expiresIn, password, isOneTime } = req.body;

        if (!filePath) {
            res.status(400).json({ error: 'Thieu filePath' });
            return;
        }

        // Kiểm tra quyền sở hữu: đường dẫn phải nằm trong thư mục của user và không chứa Path Traversal
        const pool = await connectDB();
        await ensurePublicLinkSchema(pool);
        const userResult = await pool.request()
            .input('id', sql.Int, userId)
            .query('SELECT username FROM users WHERE id = @id');

        if (userResult.recordset.length === 0) {
            res.status(404).json({ error: 'Khong tim thay nguoi dung' });
            return;
        }

        const ownerUsername = userResult.recordset[0].username;
        const userRoot = resolveSafeUserRoot(DATA_DIR, ownerUsername);
        if (!userRoot) {
            res.status(403).json({ error: 'Khong co quyen chia se file nay' });
            return;
        }

        const cleanInputPath = String(filePath).replace(/\\/g, '/').replace(/^\/+/, '');
        const hasOwnerPrefix =
            cleanInputPath === ownerUsername || cleanInputPath.startsWith(ownerUsername + '/');
        const absolutePath = hasOwnerPrefix
            ? resolveSafeChildPath(DATA_DIR, cleanInputPath)
            : resolveSafeChildPath(userRoot, cleanInputPath);

        if (!absolutePath || (absolutePath !== userRoot && !absolutePath.startsWith(userRoot + path.sep))) {
            res.status(403).json({ error: 'Khong co quyen chia se file nay' });
            return;
        }

        if (!fs.existsSync(absolutePath)) {
            res.status(404).json({ error: 'File hoac thu muc khong ton tai' });
            return;
        }

        const normalizedFilePath = path.relative(DATA_DIR, absolutePath).replace(/\\/g, '/');

        // Kiểm tra đã có link chưa (mỗi file chỉ cần 1 link, cập nhật nếu đã có)
        const existingResult = await pool.request()
            .input('owner_id', sql.Int, userId)
            .input('file_path', sql.VarChar(255), normalizedFilePath)
            .query(`
                SELECT token FROM public_links
                WHERE owner_id = @owner_id AND file_path = @file_path
            `);

        const expiresAt = parseExpiresAt(expiresIn);
        const rawPassword = typeof password === 'string' ? password.trim() : '';
        const passwordHash = rawPassword.length > 0 ? await bcrypt.hash(rawPassword, 10) : null;
        const oneTimeFlag = Boolean(isOneTime);
        const stats = fs.statSync(absolutePath);
        const isDirectory = stats.isDirectory();

        if (existingResult.recordset.length > 0) {
            // Cập nhật expires_at, password_hash, is_one_time cho link cũ
            const existingToken = existingResult.recordset[0].token;
            await pool.request()
                .input('token', sql.VarChar(36), existingToken)
                .input('expires_at', sql.DateTime, expiresAt)
                .input('password_hash', sql.VarChar(255), passwordHash)
                .input('is_one_time', sql.Bit, oneTimeFlag ? 1 : 0)
                .query(`
                    UPDATE public_links
                    SET expires_at = @expires_at,
                        password_hash = @password_hash,
                        is_one_time = @is_one_time,
                        download_count = 0,
                        created_at = GETDATE()
                    WHERE token = @token
                `);

            res.json({
                token: existingToken,
                expiresAt: expiresAt ?? null,
                hasPassword: Boolean(passwordHash),
                isOneTime: oneTimeFlag,
                isDirectory,
                message: 'Da cap nhat link chia se',
            });
            return;
        }

        const token = randomUUID();

        await pool.request()
            .input('token', sql.VarChar(36), token)
            .input('owner_id', sql.Int, userId)
            .input('file_path', sql.VarChar(255), normalizedFilePath)
            .input('expires_at', sql.DateTime, expiresAt)
            .input('password_hash', sql.VarChar(255), passwordHash)
            .input('is_one_time', sql.Bit, oneTimeFlag ? 1 : 0)
            .query(`
                INSERT INTO public_links (token, owner_id, file_path, expires_at, password_hash, is_one_time, download_count)
                VALUES (@token, @owner_id, @file_path, @expires_at, @password_hash, @is_one_time, 0)
            `);

        res.json({
            token,
            expiresAt: expiresAt ?? null,
            hasPassword: Boolean(passwordHash),
            isOneTime: oneTimeFlag,
            isDirectory,
            message: 'Da tao link chia se thanh cong',
        });
    } catch (error: any) {
        console.error('Loi khi tao public link:', error);
        res.status(500).json({ error: error.message });
    }
};

/**
 * GET /api/public-link/:token/info
 * Lấy thông tin file/folder qua link chia sẻ. Không cần xác thực.
 */
export const getPublicLinkInfo = async (req: Request, res: Response): Promise<void> => {
    try {
        const { token } = req.params;

        const pool = await connectDB();
        const result = await pool.request()
            .input('token', sql.VarChar(36), token)
            .query(`
                SELECT p.file_path, p.expires_at, p.password_hash, p.is_one_time, p.download_count, u.username AS owner_username
                FROM public_links p
                JOIN users u ON p.owner_id = u.id
                WHERE p.token = @token
            `);

        if (result.recordset.length === 0) {
            res.status(404).json({ error: 'Link khong ton tai' });
            return;
        }

        const record = result.recordset[0];

        if (isLinkExpired(record.expires_at)) {
            res.status(410).json({ error: 'Link da het han' });
            return;
        }

        if (record.is_one_time && Number(record.download_count || 0) >= 1) {
            res.status(410).json({ error: 'Link chi tai 1 lan va da duoc su dung' });
            return;
        }

        const absolutePath = resolveSafeChildPath(DATA_DIR, record.file_path);

        if (!absolutePath || !fs.existsSync(absolutePath)) {
            res.status(404).json({ error: 'Khong tim thay file tren server' });
            return;
        }

        const stats = fs.statSync(absolutePath);
        const isDirectory = stats.isDirectory();
        const fileName = path.basename(record.file_path);

        let items: { name: string; size: number; isDirectory: boolean }[] | undefined;
        if (isDirectory) {
            items = fs.readdirSync(absolutePath).map((name) => {
                const itemPath = path.join(absolutePath, name);
                const itemStats = fs.statSync(itemPath);
                return { name, size: itemStats.size, isDirectory: itemStats.isDirectory() };
            });
        }

        res.json({
            fileName,
            ownerUsername: record.owner_username,
            size: stats.size,
            filePath: record.file_path,
            isDirectory,
            expiresAt: record.expires_at ?? null,
            hasPassword: Boolean(record.password_hash),
            isOneTime: Boolean(record.is_one_time),
            ...(isDirectory && { items }),
        });
    } catch (error: any) {
        console.error('Loi khi lay thong tin public link:', error);
        res.status(500).json({ error: error.message });
    }
};

/**
 * GET /api/public-link/:token/download
 * Tải file qua link chia sẻ. Không cần xác thực.
 * Chỉ hỗ trợ file đơn (không hỗ trợ tải folder trực tiếp).
 */
export const downloadPublicLink = async (req: Request, res: Response): Promise<void> => {
    try {
        const { token } = req.params;

        const pool = await connectDB();
        const result = await pool.request()
            .input('token', sql.VarChar(36), token)
            .query(`
                SELECT file_path, expires_at, password_hash, is_one_time, download_count
                FROM public_links
                WHERE token = @token
            `);

        if (result.recordset.length === 0) {
            res.status(404).json({ error: 'Link khong ton tai' });
            return;
        }

        const {
            file_path: filePath,
            expires_at: expiresAt,
            password_hash: passwordHash,
            is_one_time: isOneTime,
            download_count: downloadCount,
        } = result.recordset[0];

        if (isLinkExpired(expiresAt)) {
            res.status(410).json({ error: 'Link da het han' });
            return;
        }

        if (isOneTime && Number(downloadCount || 0) >= 1) {
            res.status(410).json({ error: 'Link chi tai 1 lan va da duoc su dung' });
            return;
        }

        if (passwordHash) {
            const suppliedPassword =
                req.body?.password ??
                req.headers['x-link-password'] ??
                req.query?.password;
            if (!suppliedPassword) {
                res.status(401).json({ error: 'Link yeu cau mat khau', requirePassword: true });
                return;
            }
            const isValid = await bcrypt.compare(String(suppliedPassword), passwordHash);
            if (!isValid) {
                res.status(403).json({ error: 'Mat khau khong chinh xac' });
                return;
            }
        }

        const absolutePath = resolveSafeChildPath(DATA_DIR, filePath);

        if (!absolutePath || !fs.existsSync(absolutePath)) {
            res.status(404).json({ error: 'File khong ton tai tren server' });
            return;
        }

        const stats = fs.statSync(absolutePath);
        if (stats.isDirectory()) {
            res.status(400).json({ error: 'Khong the tai truc tiep thu muc. Vui long tai tung file.' });
            return;
        }

        if (isOneTime) {
            const claimResult = await pool.request()
                .input('token', sql.VarChar(36), token)
                .query(`
                    UPDATE public_links
                    SET download_count = download_count + 1
                    WHERE token = @token AND (is_one_time = 0 OR download_count = 0)
                `);
            if (claimResult.rowsAffected[0] === 0) {
                res.status(410).json({ error: 'Link chi tai 1 lan va da duoc su dung' });
                return;
            }
        } else {
            await pool.request()
                .input('token', sql.VarChar(36), token)
                .query(`UPDATE public_links SET download_count = download_count + 1 WHERE token = @token`);
        }

        res.download(absolutePath);
    } catch (error: any) {
        console.error('Loi khi tai file qua public link:', error);
        res.status(500).json({ error: error.message });
    }
};

/**
 * DELETE /api/public-link
 * Thu hồi link chia sẻ. Yêu cầu xác thực JWT.
 */
export const deletePublicLink = async (req: AuthRequest, res: Response): Promise<void> => {
    try {
        const userId = req.user?.id;
        if (!userId) {
            res.status(401).json({ error: 'Khong the xac thuc nguoi dung' });
            return;
        }

        const { filePath, token } = req.body;

        const pool = await connectDB();
        let deleteResult;

        if (token) {
            // Thu hồi theo token cụ thể
            deleteResult = await pool.request()
                .input('token', sql.VarChar(36), String(token))
                .input('owner_id', sql.Int, userId)
                .query(`
                    DELETE FROM public_links
                    WHERE token = @token AND owner_id = @owner_id
                `);
        } else if (filePath) {
            // Thu hồi theo đường dẫn file (hỗ trợ cả dạng tương đối và dạng có prefix username/)
            const userResult = await pool.request()
                .input('id', sql.Int, userId)
                .query('SELECT username FROM users WHERE id = @id');
            const ownerUsername = userResult.recordset[0]?.username || '';
            const cleanInput = String(filePath).replace(/\\/g, '/').replace(/^\/+/, '');
            const prefixedPath = ownerUsername && !cleanInput.startsWith(ownerUsername + '/')
                ? `${ownerUsername}/${cleanInput}`
                : cleanInput;

            deleteResult = await pool.request()
                .input('owner_id', sql.Int, userId)
                .input('file_path_1', sql.VarChar(255), cleanInput)
                .input('file_path_2', sql.VarChar(255), prefixedPath)
                .query(`
                    DELETE FROM public_links
                    WHERE owner_id = @owner_id AND (file_path = @file_path_1 OR file_path = @file_path_2)
                `);
        } else {
            res.status(400).json({ error: 'Can cung cap token hoac filePath' });
            return;
        }

        if (deleteResult.rowsAffected[0] > 0) {
            res.json({ message: 'Da thu hoi quyen truy cap cong khai' });
        } else {
            res.status(404).json({ error: 'Khong co lien ket nao de thu hoi hoac ban khong co quyen' });
        }
    } catch (error: any) {
        console.error('Loi khi xoa public link:', error);
        res.status(500).json({ error: error.message });
    }
};

/**
 * GET /api/public-link/my-links
 * Lấy danh sách tất cả link chia sẻ của người dùng hiện tại.
 */
export const getMyPublicLinks = async (req: AuthRequest, res: Response): Promise<void> => {
    try {
        const userId = req.user?.id;
        if (!userId) {
            res.status(401).json({ error: 'Khong the xac thuc nguoi dung' });
            return;
        }

        const pool = await connectDB();
        await ensurePublicLinkSchema(pool);
        const result = await pool.request()
            .input('owner_id', sql.Int, userId)
            .query(`
                SELECT token, file_path, created_at, expires_at, password_hash, is_one_time, download_count
                FROM public_links
                WHERE owner_id = @owner_id
                ORDER BY created_at DESC
            `);

        const links = result.recordset.map((row) => {
            const isOneTime = Boolean(row.is_one_time);
            const downloadCount = Number(row.download_count || 0);
            return {
                token: row.token,
                filePath: row.file_path,
                fileName: path.basename(row.file_path),
                createdAt: row.created_at,
                expiresAt: row.expires_at ?? null,
                isExpired: isLinkExpired(row.expires_at),
                hasPassword: Boolean(row.password_hash),
                isOneTime,
                downloadCount,
                isExhausted: isOneTime && downloadCount >= 1,
            };
        });

        res.json({ data: links });
    } catch (error: any) {
        console.error('Loi khi lay danh sach public link:', error);
        res.status(500).json({ error: error.message });
    }
};

const sendAppDeepLinkRedirectPage = (
    res: Response,
    title: string,
    description: string,
    appDeepLink: string,
    androidIntentLink: string
): void => {
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    res.send(`<!DOCTYPE html>
<html lang="vi">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>${title}</title>
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background: #f5f7fb; margin: 0; display: flex; align-items: center; justify-content: center; min-height: 100vh; padding: 20px; }
    .card { background: #fff; border-radius: 16px; padding: 28px 24px; max-width: 380px; width: 100%; text-align: center; box-shadow: 0 8px 24px rgba(0,0,0,0.08); }
    h2 { margin: 0 0 10px; font-size: 20px; color: #111827; }
    p { margin: 0 0 22px; font-size: 14px; color: #6b7280; line-height: 1.5; }
    .btn { display: inline-block; background: #2563eb; color: #fff; text-decoration: none; font-weight: 600; padding: 12px 22px; border-radius: 10px; font-size: 15px; }
  </style>
</head>
<body>
  <div class="card">
    <h2>${title}</h2>
    <p>${description}</p>
    <a class="btn" href="${androidIntentLink}">Mở trong ứng dụng</a>
  </div>
  <script>
    (function () {
      var hash = window.location.hash || '';
      var targetApp = ${JSON.stringify(appDeepLink)} + hash;
      var btn = document.querySelector('.btn');
      if (btn && hash && hash.indexOf('#k=') === 0) {
        var kVal = encodeURIComponent(hash.slice(3));
        var href = btn.getAttribute('href') || '';
        var intentIdx = href.indexOf('#Intent;');
        if (intentIdx !== -1) {
          var basePart = href.slice(0, intentIdx);
          var sep = basePart.indexOf('?') === -1 ? '?' : '&';
          btn.setAttribute('href', basePart + sep + 'k=' + kVal + href.slice(intentIdx));
        }
      }
      setTimeout(function () { window.location.href = targetApp; }, 150);
    })();
  </script>
</body>
</html>`);
};

/**
 * GET /share/internal?owner=...&path=...
 * Trang chuyển hướng mở liên kết nội bộ trong ứng dụng Android.
 */
export const renderInternalLinkRedirectPage = (req: Request, res: Response): void => {
    const owner = String(req.query.owner || '').trim();
    const filePath = String(req.query.path || '').trim();
    if (!owner || !filePath) {
        res.status(400).send('Liên kết nội bộ không hợp lệ.');
        return;
    }

    const query = `owner=${encodeURIComponent(owner)}&path=${encodeURIComponent(filePath)}`;
    const appDeepLink = `filemanagementapp://file?${query}`;
    const androidIntentLink = `intent://file?${query}#Intent;scheme=filemanagementapp;package=com.example.filemanagementapp;end`;
    sendAppDeepLinkRedirectPage(
        res,
        'Liên kết chia sẻ nội bộ',
        'Nhấn nút bên dưới để mở tệp trong ứng dụng File Management (yêu cầu đăng nhập và có quyền truy cập).',
        appDeepLink,
        androidIntentLink
    );
};

/**
 * GET /share/:token
 * Trang chuyển hướng mở ứng dụng Android từ link HTTPS chia sẻ công khai.
 */
export const renderPublicLinkRedirectPage = (req: Request, res: Response): void => {
    const rawToken = String(req.params.token || '').trim();
    if (!/^[a-fA-F0-9-]{8,64}$/.test(rawToken)) {
        res.status(400).send('Liên kết chia sẻ không hợp lệ.');
        return;
    }

    const appDeepLink = `filemanagementapp://file?token=${encodeURIComponent(rawToken)}`;
    const androidIntentLink = `intent://file?token=${encodeURIComponent(rawToken)}#Intent;scheme=filemanagementapp;package=com.example.filemanagementapp;end`;
    sendAppDeepLinkRedirectPage(
        res,
        'Liên kết chia sẻ tệp',
        'Nhấn nút bên dưới để mở tệp trong ứng dụng File Management.',
        appDeepLink,
        androidIntentLink
    );
};
