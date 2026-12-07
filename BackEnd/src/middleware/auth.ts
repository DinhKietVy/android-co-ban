import { Response, NextFunction } from 'express';
import jwt from 'jsonwebtoken';
import sql from 'mssql';
import { AuthRequest } from '../types';
import { generateAccessToken } from '../utils/token';
import { connectDB } from '../config/database';

const handleRefreshToken = (req: AuthRequest, res: Response, next: NextFunction, refreshToken: string): void => {
    jwt.verify(refreshToken, process.env.JWT_SECRET!, async (err2: any, decoded2: any) => {
        if (err2 || !decoded2) {
            return res.status(403).json({ message: 'Refresh token không hợp lệ' });
        }

        const user = decoded2 as { id: string | number; account?: string };
        let account = user.account || '';

        if (!account && user.id) {
            try {
                const pool = await connectDB();
                const result = await pool.request()
                    .input('id', sql.Int, Number(user.id))
                    .query('SELECT username FROM users WHERE id = @id');
                account = result.recordset[0]?.username || '';
            } catch {
                // Keep empty; downstream handlers will reject with 401 if missing
            }
        }

        const newAccessToken = generateAccessToken({ id: user.id, account });
        res.cookie('accessToken', newAccessToken, {
            httpOnly: true,
            secure: process.env.NODE_ENV === 'production',
            sameSite: 'lax',
            maxAge: 15 * 60 * 1000,
        });
        req.user = { id: user.id, account };
        next();
    });
};

export const authenticateToken = (req: AuthRequest, res: Response, next: NextFunction): void => {
    const token = req.cookies?.accessToken;
    const refreshToken = req.cookies?.refreshToken;

    if (!token) {
        if (!refreshToken) {
            res.status(401).json({ message: 'Không có token' });
            return;
        }
        handleRefreshToken(req, res, next, refreshToken);
        return;
    }

    jwt.verify(token, process.env.JWT_SECRET!, (err: any, decoded: any) => {
        if (err || !decoded) {
            if (err?.name === 'TokenExpiredError' && refreshToken) {
                handleRefreshToken(req, res, next, refreshToken);
                return;
            }
            return res.status(403).json({ message: 'Token không hợp lệ' });
        }

        req.user = decoded as { id: string | number; account: string };

        return next();
    });
};
