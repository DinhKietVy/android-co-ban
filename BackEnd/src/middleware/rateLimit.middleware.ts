
import rateLimit, { ipKeyGenerator } from "express-rate-limit";
import type { Request, Response } from "express";

const createRateLimitHandler = (message: string) => (req: Request, res: Response) => {
    res.status(429).json({
        success: false,
        statusCode: 429,
        error: message,
        message,
        retryAfter: res.getHeader("Retry-After")
    });
};

// Giới hạn chung toàn API chống spam/DoS
export const rateLimitMiddleware = rateLimit({
    windowMs: 5 * 60 * 1000,
    limit: 500,
    standardHeaders: "draft-8",
    legacyHeaders: false,
    handler: createRateLimitHandler("Too many requests. Please try again later.")
});

// Chống Brute-force đăng nhập: khóa tạm 15 phút theo cặp IP + tài khoản nếu sai quá 5 lần
export const loginRateLimiter = rateLimit({
    windowMs: 15 * 60 * 1000,
    limit: 5,
    skipSuccessfulRequests: true,
    standardHeaders: "draft-8",
    legacyHeaders: false,
    keyGenerator: (req: Request) => {
        const ipKey = ipKeyGenerator(req.ip || req.socket?.remoteAddress || "unknown");
        const identifier = String(req.body?.username || req.body?.email || "").trim().toLowerCase();
        return identifier ? `${ipKey}:${identifier}` : ipKey;
    },
    handler: createRateLimitHandler(
        "Tài khoản này đã đăng nhập sai quá 5 lần. Vui lòng thử lại sau 15 phút."
    )
});

// Chống spam gửi OTP quên mật khẩu: tối đa 1 lần / 60 giây
export const forgotPasswordRateLimiter = rateLimit({
    windowMs: 60 * 1000,
    limit: 1,
    standardHeaders: "draft-8",
    legacyHeaders: false,
    handler: createRateLimitHandler(
        "Vui lòng đợi 60 giây trước khi yêu cầu gửi lại mã OTP."
    )
});

// Chống vét cạn mã OTP 6 chữ số (2FA / Reset Password)
export const otpVerifyRateLimiter = rateLimit({
    windowMs: 15 * 60 * 1000,
    limit: 10,
    skipSuccessfulRequests: true,
    standardHeaders: "draft-8",
    legacyHeaders: false,
    handler: createRateLimitHandler(
        "Bạn đã thử mã OTP sai quá nhiều lần. Vui lòng thử lại sau 15 phút."
    )
});
