import { Request, Response } from 'express';
import { connectDB } from '../config/database';
import sql from 'mssql';
import fs from 'fs';
import path from 'path';
import multer from 'multer';
import sharp from 'sharp';
import ffmpeg from 'fluent-ffmpeg';
import libre from 'libreoffice-convert';
import util from 'util';
import AdmZip from 'adm-zip';
import { AuthRequest } from '../types';
import {
  getAuthenticatedUsername,
  isBlockedExecutable,
  resolveSafeChildPath,
  resolveSafeUserRoot,
  sanitizeFileName,
} from '../utils/pathSecurity';

const DATA_ROOT = path.resolve(__dirname, '../../data');
const BIN_ROOT = path.resolve(__dirname, '../../bin');
const MAX_UPLOAD_SIZE_BYTES = 100 * 1024 * 1024; // 100 MB

// Cấu hình storage cho multer
const storage = multer.diskStorage({
  destination: (req, file, cb) => {
    // LƯU Ý: Phía client (frontend) cần gửi 'username' và 'targetPath' TRƯỚC trường 'file' trong form-data
    const { username, targetPath } = req.body;

    if (!username) {
      return cb(new Error('Thiếu username trong request body (hoặc không được gửi trước file)'), '');
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    if (!userRootPath) {
      return cb(new Error('Đường dẫn người dùng không hợp lệ'), '');
    }

    const absoluteTargetPath = resolveSafeChildPath(userRootPath, targetPath || '');
    if (!absoluteTargetPath) {
      return cb(new Error('Đường dẫn upload không hợp lệ'), '');
    }

    // Kiểm tra và tạo thư mục nếu chưa tồn tại
    if (!fs.existsSync(absoluteTargetPath)) {
      fs.mkdirSync(absoluteTargetPath, { recursive: true });
    }

    // Lưu lại đường dẫn để dùng ở hàm filename
    (req as any).uploadDestination = absoluteTargetPath;

    cb(null, absoluteTargetPath);
  },
  filename: (req, file, cb) => {
    const absoluteTargetPath = (req as any).uploadDestination;
    let finalName = sanitizeFileName(file.originalname);

    if (absoluteTargetPath) {
      let counter = 1;
      let ext = path.extname(finalName);
      let baseName = path.basename(finalName, ext);
      if (ext.toLowerCase() === '.enc') {
        const innerExt = path.extname(baseName);
        if (innerExt) {
          baseName = path.basename(baseName, innerExt);
          ext = `${innerExt}${ext}`;
        }
      }

      while (fs.existsSync(path.join(absoluteTargetPath, finalName))) {
        finalName = `${baseName} (${counter})${ext}`;
        counter++;
      }
    } else {
      // Fallback nếu không có absoluteTargetPath
      finalName = `${Date.now()}-${finalName}`;
    }

    cb(null, finalName);
  }
});

// Khởi tạo middleware multer với fileFilter & giới hạn dung lượng chống DoS đĩa
const upload = multer({
  storage,
  limits: { fileSize: MAX_UPLOAD_SIZE_BYTES },
  fileFilter: (req, file, cb) => {
    if (isBlockedExecutable(file.originalname)) {
      return cb(new Error('Định dạng tệp thực thi không được phép tải lên vì lý do bảo mật'));
    }
    cb(null, true);
  },
}).single('file');

export const uploadData = (req: Request, res: Response) => {
  // Gọi hàm middleware upload bên trong controller để dễ dàng xử lý lỗi
  upload(req, res, function (err) {
    if (err instanceof multer.MulterError) {
      if (err.code === 'LIMIT_FILE_SIZE') {
        return res.status(413).json({ error: 'Kích thước tệp vượt quá giới hạn tối đa (100 MB)' });
      }
      return res.status(400).json({ error: 'Lỗi khi upload file', detail: err.message });
    } else if (err) {
      return res.status(400).json({ error: err.message });
    }

    const { username, targetPath } = req.body;
    const file = req.file;

    if (!username) {
      return res.status(400).json({ error: 'Thiếu username' });
    }

    if (!file) {
      return res.status(400).json({ error: 'Thiếu file upload' });
    }

    return res.status(200).json({
      message: 'Upload dữ liệu thành công',
      data: {
        username,
        targetPath: targetPath || '',
        filename: file.filename,
        originalName: file.originalname,
        path: file.path,
        size: file.size,
        mimetype: file.mimetype
      }
    });
  });
};

// API cập nhật nội dung file (Ghi đè)
export const updateFileContent = async (req: Request, res: Response) => {
  try {
    const { username, filePath, content, callerUsername } = req.body;

    if (!username || !filePath || content === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, filePath, content)' });
    }

    const caller = callerUsername || (req as AuthRequest).user?.account;
    if (caller && caller !== username) {
      // Người sửa khác người sở hữu: kiểm tra quyền WRITE qua bảng share_file
      const pool = await connectDB();
      const normalizedPath = String(filePath).replace(/\\/g, '/');
      const permCheck = await pool.request()
        .input('owner', sql.VarChar(255), username)
        .input('target', sql.VarChar(255), caller)
        .input('file_path', sql.VarChar(255), normalizedPath)
        .query(`
          SELECT sf.permission
          FROM share_file sf
          INNER JOIN users o ON sf.owner_id = o.id
          INNER JOIN users t ON sf.target_id = t.id
          WHERE o.username = @owner AND t.username = @target AND sf.file_path = @file_path
        `);
      if (permCheck.recordset.length === 0) {
        return res.status(403).json({ error: 'File này chưa được chia sẻ với bạn' });
      }
      if (permCheck.recordset[0].permission !== 'WRITE') {
        return res.status(403).json({ error: 'Bạn chỉ có quyền xem (READ), không thể chỉnh sửa file này' });
      }
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const absoluteFilePath = userRootPath ? resolveSafeChildPath(userRootPath, filePath) : null;

    if (!absoluteFilePath || absoluteFilePath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn không hợp lệ' });
    }

    if (!fs.existsSync(absoluteFilePath)) {
      return res.status(404).json({ error: 'Không tìm thấy file để cập nhật' });
    }

    const stats = fs.statSync(absoluteFilePath);
    if (!stats.isFile()) {
      return res.status(400).json({ error: 'Đường dẫn phải trỏ tới một file' });
    }

    fs.writeFileSync(absoluteFilePath, content, 'utf8');

    return res.status(200).json({
      message: 'Cập nhật nội dung file thành công',
      data: {
        filePath: filePath,
        size: Buffer.byteLength(content, 'utf8')
      }
    });
  } catch (error: any) {
    console.error('Error updating file content:', error);
    return res.status(500).json({ error: 'Lỗi server khi cập nhật file', detail: error.message });
  }
};

// API tạo folder
export const createFolder = (req: Request, res: Response) => {
  try {
    const { username, targetPath, folderName } = req.body;

    if (!username || !folderName || targetPath === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, targetPath, folderName)' });
    }

    // Làm sạch tên folder mới để tránh ký tự đặc biệt
    const safeFolderName = String(folderName).replace(/[^a-zA-Z0-9_\-\s]/g, '').trim();
    if (!safeFolderName) {
      return res.status(400).json({ error: 'Tên thư mục không hợp lệ' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const absoluteTargetPath = userRootPath ? resolveSafeChildPath(userRootPath, targetPath) : null;

    // Chống Path Traversal: Đảm bảo đường dẫn đích phải nằm trong thư mục gốc của user
    if (!userRootPath || !absoluteTargetPath) {
      return res.status(403).json({ error: 'Đường dẫn không hợp lệ' });
    }

    // YÊU CẦU: Đường dẫn thư mục cha phải tồn tại
    if (!fs.existsSync(absoluteTargetPath) || !fs.statSync(absoluteTargetPath).isDirectory()) {
      return res.status(404).json({ error: 'Đường dẫn thư mục cha không tồn tại' });
    }

    // Đường dẫn tuyệt đối của thư mục sẽ được tạo
    const folderPathToCreate = path.join(absoluteTargetPath, safeFolderName);

    // Kiểm tra xem folder mới này đã tồn tại chưa
    if (fs.existsSync(folderPathToCreate)) {
      return res.status(400).json({ error: 'Thư mục này đã tồn tại' });
    }

    // Tạo folder mới
    fs.mkdirSync(folderPathToCreate);

    return res.status(201).json({
      message: 'Tạo thư mục thành công',
      data: {
        username,
        targetPath,
        folderName: safeFolderName
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// API di chuyển file
export const moveFile = (req: Request, res: Response) => {
  try {
    const { username, sourceFilePath, targetFolderPath } = req.body;

    if (!username || sourceFilePath === undefined || targetFolderPath === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, sourceFilePath, targetFolderPath)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    if (!userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn người dùng không hợp lệ' });
    }

    // Kiểm tra đường dẫn file nguồn
    const absoluteSourcePath = resolveSafeChildPath(userRootPath, sourceFilePath);
    if (!absoluteSourcePath || absoluteSourcePath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file nguồn không hợp lệ' });
    }

    if (!fs.existsSync(absoluteSourcePath) || !fs.statSync(absoluteSourcePath).isFile()) {
      return res.status(404).json({ error: 'File nguồn không tồn tại' });
    }

    let absoluteTargetFolderPath = resolveSafeChildPath(userRootPath, targetFolderPath);
    let fileName = path.basename(absoluteSourcePath);
    let newFilePath = '';
    let metaFilePath = '';

    if (targetFolderPath === "RESTORE" && sourceFilePath.startsWith("trash")) {
      // Khôi phục từ thùng rác
      metaFilePath = absoluteSourcePath + '.meta.json';
      if (fs.existsSync(metaFilePath)) {
        const meta = JSON.parse(fs.readFileSync(metaFilePath, 'utf8'));
        const originalPathMeta = String(meta.originalPath || '');
        const resolvedRestoreDir = resolveSafeChildPath(userRootPath, path.dirname(originalPathMeta));
        if (!resolvedRestoreDir) {
          return res.status(403).json({ error: 'Đường dẫn khôi phục không hợp lệ' });
        }
        absoluteTargetFolderPath = resolvedRestoreDir;
        fileName = sanitizeFileName(path.basename(originalPathMeta));
      } else {
        // Fallback về thư mục gốc nếu không có metadata
        absoluteTargetFolderPath = userRootPath;
        fileName = sanitizeFileName(fileName.replace(/^\d{13}_/, ''));
      }

      if (!fs.existsSync(absoluteTargetFolderPath)) {
        fs.mkdirSync(absoluteTargetFolderPath, { recursive: true });
      }
      newFilePath = path.join(absoluteTargetFolderPath, fileName);

      // Chống trùng lặp khi khôi phục
      let counter = 1;
      const ext = path.extname(fileName);
      const base = path.basename(fileName, ext);
      while (fs.existsSync(newFilePath)) {
        newFilePath = path.join(absoluteTargetFolderPath, `${base} (${counter})${ext}`);
        counter++;
      }
    } else {
      // Di chuyển thông thường hoặc vào trash
      if (!absoluteTargetFolderPath) {
        return res.status(403).json({ error: 'Đường dẫn thư mục đích không hợp lệ' });
      }

      if (!fs.existsSync(absoluteTargetFolderPath) || !fs.statSync(absoluteTargetFolderPath).isDirectory()) {
        return res.status(404).json({ error: 'Thư mục đích không tồn tại' });
      }

      if (targetFolderPath === "trash") {
        fileName = `${Date.now()}_${fileName}`;
      }
      newFilePath = path.join(absoluteTargetFolderPath, fileName);

      if (fs.existsSync(newFilePath)) {
        return res.status(400).json({ error: 'Đã có file cùng tên tại thư mục đích' });
      }
    }

    fs.renameSync(absoluteSourcePath, newFilePath);

    // Xử lý metadata
    if (targetFolderPath === "trash") {
      fs.writeFileSync(newFilePath + '.meta.json', JSON.stringify({ originalPath: sourceFilePath, deletedAt: Date.now() }));
    } else if (targetFolderPath === "RESTORE" && metaFilePath && fs.existsSync(metaFilePath)) {
      fs.unlinkSync(metaFilePath);
    }

    return res.status(200).json({
      message: targetFolderPath === "RESTORE" ? 'Khôi phục file thành công' : 'Di chuyển file thành công',
      data: {
        username,
        fileName: path.basename(newFilePath),
        from: sourceFilePath,
        to: targetFolderPath
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

export const moveFolder = (req: Request, res: Response) => {
  try {
    const { username, sourceFolderPath, targetFolderPath } = req.body;

    if (!username || sourceFolderPath === undefined || targetFolderPath === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, sourceFolderPath, targetFolderPath)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    if (!userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn người dùng không hợp lệ' });
    }

    // Kiểm tra đường dẫn thư mục nguồn
    const absoluteSourcePath = resolveSafeChildPath(userRootPath, sourceFolderPath);
    if (!absoluteSourcePath) {
      return res.status(403).json({ error: 'Đường dẫn thư mục nguồn không hợp lệ' });
    }

    // Không cho phép di chuyển chính thư mục gốc của user
    if (absoluteSourcePath === userRootPath) {
      return res.status(400).json({ error: 'Không thể di chuyển thư mục gốc của người dùng' });
    }

    if (!fs.existsSync(absoluteSourcePath) || !fs.statSync(absoluteSourcePath).isDirectory()) {
      return res.status(404).json({ error: 'Thư mục nguồn không tồn tại' });
    }

    let absoluteTargetFolderPath = resolveSafeChildPath(userRootPath, targetFolderPath);
    let folderName = path.basename(absoluteSourcePath);
    let newFolderPath = '';
    let metaFilePath = '';

    if (targetFolderPath === "RESTORE" && sourceFolderPath.startsWith("trash")) {
      // Khôi phục từ thùng rác
      metaFilePath = absoluteSourcePath + '.meta.json';
      if (fs.existsSync(metaFilePath)) {
        const meta = JSON.parse(fs.readFileSync(metaFilePath, 'utf8'));
        const originalPathMeta = String(meta.originalPath || '');
        const resolvedRestoreDir = resolveSafeChildPath(userRootPath, path.dirname(originalPathMeta));
        if (!resolvedRestoreDir) {
          return res.status(403).json({ error: 'Đường dẫn khôi phục không hợp lệ' });
        }
        absoluteTargetFolderPath = resolvedRestoreDir;
        folderName = sanitizeFileName(path.basename(originalPathMeta));
      } else {
        absoluteTargetFolderPath = userRootPath;
        folderName = sanitizeFileName(folderName.replace(/^\d{13}_/, ''));
      }

      if (!fs.existsSync(absoluteTargetFolderPath)) {
        fs.mkdirSync(absoluteTargetFolderPath, { recursive: true });
      }
      newFolderPath = path.join(absoluteTargetFolderPath, folderName);

      // Chống trùng lặp khi khôi phục
      let counter = 1;
      const base = folderName;
      while (fs.existsSync(newFolderPath)) {
        newFolderPath = path.join(absoluteTargetFolderPath, `${base} (${counter})`);
        counter++;
      }
    } else {
      // Kiểm tra đường dẫn thư mục đích
      if (!absoluteTargetFolderPath) {
        return res.status(403).json({ error: 'Đường dẫn thư mục đích không hợp lệ' });
      }

      if (!fs.existsSync(absoluteTargetFolderPath) || !fs.statSync(absoluteTargetFolderPath).isDirectory()) {
        return res.status(404).json({ error: 'Thư mục đích không tồn tại' });
      }

      // Đảm bảo không di chuyển thư mục cha vào trong thư mục con
      if (absoluteTargetFolderPath === absoluteSourcePath || absoluteTargetFolderPath.startsWith(absoluteSourcePath + path.sep)) {
        return res.status(400).json({ error: 'Không thể di chuyển thư mục vào bên trong chính nó hoặc các thư mục con của nó' });
      }

      if (targetFolderPath === "trash") {
        folderName = `${Date.now()}_${folderName}`;
      }
      newFolderPath = path.join(absoluteTargetFolderPath, folderName);

      if (fs.existsSync(newFolderPath)) {
        return res.status(400).json({ error: 'Đã có thư mục hoặc file cùng tên tại vị trí đích' });
      }
    }

    // Di chuyển thư mục
    fs.renameSync(absoluteSourcePath, newFolderPath);

    // Xử lý metadata
    if (targetFolderPath === "trash") {
      fs.writeFileSync(newFolderPath + '.meta.json', JSON.stringify({ originalPath: sourceFolderPath, deletedAt: Date.now() }));
    } else if (targetFolderPath === "RESTORE" && metaFilePath && fs.existsSync(metaFilePath)) {
      fs.unlinkSync(metaFilePath);
    }

    return res.status(200).json({
      message: targetFolderPath === "RESTORE" ? 'Khôi phục thư mục thành công' : 'Di chuyển thư mục thành công',
      data: {
        username,
        folderName: path.basename(newFolderPath),
        from: sourceFolderPath,
        to: targetFolderPath
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// API xoá file
export const deleteFile = (req: Request, res: Response) => {
  try {
    const { username, filePath } = req.body;

    if (!username || filePath === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, filePath)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const binUserPath = resolveSafeUserRoot(BIN_ROOT, username);
    if (!userRootPath || !binUserPath) {
      return res.status(403).json({ error: 'Đường dẫn người dùng không hợp lệ' });
    }

    // Kiểm tra đường dẫn file
    const absoluteFilePath = resolveSafeChildPath(userRootPath, filePath);

    // Chống Path Traversal
    if (!absoluteFilePath || absoluteFilePath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file không hợp lệ' });
    }

    if (!fs.existsSync(absoluteFilePath)) {
      return res.status(404).json({ error: 'File không tồn tại' });
    }

    // Đảm bảo đây là file, không phải thư mục
    if (!fs.statSync(absoluteFilePath).isFile()) {
      return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một file' });
    }

    // Đưa file vào thư mục bin/username thay vì xoá vĩnh viễn
    if (!fs.existsSync(binUserPath)) {
      fs.mkdirSync(binUserPath, { recursive: true });
    }

    const fileName = path.basename(absoluteFilePath);
    const newFilePath = path.join(binUserPath, `${Date.now()}-${fileName}`);

    fs.renameSync(absoluteFilePath, newFilePath);

    return res.status(200).json({
      message: 'Xoá file thành công',
      data: {
        username,
        filePath
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// API xoá thư mục (xoá đệ quy toàn bộ thư mục con và file bên trong)
export const deleteFolder = (req: Request, res: Response) => {
  try {
    const { username, folderPath } = req.body;

    if (!username || folderPath === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, folderPath)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const binUserPath = resolveSafeUserRoot(BIN_ROOT, username);
    if (!userRootPath || !binUserPath) {
      return res.status(403).json({ error: 'Đường dẫn người dùng không hợp lệ' });
    }

    // Kiểm tra đường dẫn thư mục
    const absoluteFolderPath = resolveSafeChildPath(userRootPath, folderPath);

    // Chống Path Traversal
    if (!absoluteFolderPath) {
      return res.status(403).json({ error: 'Đường dẫn thư mục không hợp lệ' });
    }

    // KHÔNG cho phép xoá chính thư mục gốc của user
    if (absoluteFolderPath === userRootPath) {
      return res.status(400).json({ error: 'Không được phép xoá thư mục gốc của người dùng' });
    }

    if (!fs.existsSync(absoluteFolderPath)) {
      return res.status(404).json({ error: 'Thư mục không tồn tại' });
    }

    // Đảm bảo đây là thư mục, không phải file
    if (!fs.statSync(absoluteFolderPath).isDirectory()) {
      return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một thư mục' });
    }

    // Đưa toàn bộ file trong thư mục (và các thư mục con) vào thùng rác
    if (!fs.existsSync(binUserPath)) {
      fs.mkdirSync(binUserPath, { recursive: true });
    }

    // Hàm đệ quy duyệt qua các file và di chuyển
    const moveFilesToBin = (dirPath: string) => {
      const items = fs.readdirSync(dirPath, { withFileTypes: true });
      for (const item of items) {
        const itemPath = path.join(dirPath, item.name);
        if (item.isDirectory()) {
          moveFilesToBin(itemPath); // Đệ quy vào thư mục con
        } else if (item.isFile()) {
          const newFilePath = path.join(binUserPath, `${Date.now()}-${item.name}`);
          fs.renameSync(itemPath, newFilePath);
        }
      }
    };

    // Thực hiện di chuyển tất cả file
    moveFilesToBin(absoluteFolderPath);

    // Xoá cấu trúc thư mục (bây giờ chỉ còn các thư mục con rỗng)
    fs.rmSync(absoluteFolderPath, { recursive: true, force: true });

    return res.status(200).json({
      message: 'Đưa toàn bộ file trong thư mục vào thùng rác và xoá thư mục thành công',
      data: {
        username,
        folderPath
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// API lấy danh sách dữ liệu (files và thư mục con)
export const listDirectory = (req: Request, res: Response) => {
  try {
    const { username, folderPath } = req.body;

    if (!username || folderPath === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, folderPath)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const absoluteFolderPath = userRootPath ? resolveSafeChildPath(userRootPath, folderPath) : null;

    // Chống Path Traversal
    if (!userRootPath || !absoluteFolderPath) {
      return res.status(403).json({ error: 'Đường dẫn thư mục không hợp lệ' });
    }

    if (!fs.existsSync(absoluteFolderPath)) {
      return res.status(404).json({ error: 'Thư mục không tồn tại' });
    }

    if (!fs.statSync(absoluteFolderPath).isDirectory()) {
      return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một thư mục' });
    }

    // Hàm đệ quy tính tổng dung lượng của toàn bộ thư mục user
    const getTotalSize = (dirPath: string): number => {
      let totalSize = 0;
      try {
        const dirItems = fs.readdirSync(dirPath, { withFileTypes: true });
        for (const dirItem of dirItems) {
          const childPath = path.join(dirPath, dirItem.name);
          if (dirItem.isDirectory()) {
            const lowerName = dirItem.name.toLowerCase();
            if (lowerName !== 'ai' && lowerName !== '.ai') {
              totalSize += getTotalSize(childPath);
            }
          } else if (dirItem.isFile()) {
            try {
              totalSize += fs.statSync(childPath).size;
            } catch (e) { }
          }
        }
      } catch (e) { }
      return totalSize;
    };

    const totalUsedBytes = getTotalSize(userRootPath);

    // Đọc danh sách các mục bên trong thư mục
    const items = fs.readdirSync(absoluteFolderPath, { withFileTypes: true });

    const folders: any[] = [];
    const files: any[] = [];

    for (const item of items) {
      if (item.name.endsWith('.meta.json')) {
        continue;
      }

      const itemPath = path.join(absoluteFolderPath, item.name);
      try {
        const stats = fs.statSync(itemPath);
        let itemModifiedAt = stats.mtime;

        if (folderPath === 'trash') {
          const metaPath = itemPath + '.meta.json';
          if (fs.existsSync(metaPath)) {
            try {
              const meta = JSON.parse(fs.readFileSync(metaPath, 'utf8'));
              if (meta.deletedAt) {
                itemModifiedAt = new Date(meta.deletedAt);
              }
            } catch (e) { }
          }
        }

        if (item.isDirectory()) {
          // Tính số lượng mục con ngay bên trong thư mục này
          let itemCount = 0;
          try {
            // Lọc bỏ file .meta.json khi đếm số lượng mục con
            const childItems = fs.readdirSync(itemPath);
            itemCount = childItems.filter(child => !child.endsWith('.meta.json')).length;
          } catch (e) {
            // Bỏ qua nếu không có quyền đọc
          }

          folders.push({
            name: item.name,
            itemCount: itemCount,
            createdAt: stats.birthtime,
            modifiedAt: itemModifiedAt
          });
        } else if (item.isFile()) {
          files.push({
            name: item.name,
            size: stats.size, // Kích thước tính bằng byte
            createdAt: stats.birthtime,
            modifiedAt: itemModifiedAt
          });
        }
      } catch (err) {
        // Bỏ qua nếu có lỗi không đọc được stat của một file nào đó
      }
    }

    return res.status(200).json({
      message: 'Lấy dữ liệu thành công',
      data: {
        username,
        currentFolder: folderPath,
        totalUsedBytes,
        folders,
        files
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// API tải file
export const downloadFile = async (req: AuthRequest, res: Response) => {
  try {
    const query = req.query ?? {};
    const body = req.body ?? {};

    // Lấy dữ liệu từ query (nếu là GET request) hoặc body (nếu là POST request)
    const username = query.username || body.username;
    const filePath = query.filePath || body.filePath;

    if (!username || !filePath) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, filePath)' });
    }

    const usernameStr = String(username).trim();
    const userRootPath = resolveSafeUserRoot(DATA_ROOT, usernameStr);
    if (!userRootPath) {
      return res.status(400).json({ error: 'Username không hợp lệ' });
    }

    // Lấy callerUsername từ JWT token (đã xác thực qua authenticateToken middleware)
    // Không lấy từ body/query để tránh client tự khai báo danh tính giả
    const callerUsernameStr = getAuthenticatedUsername(req);

    if (!callerUsernameStr) {
      return res.status(401).json({ error: 'Không xác định được người dùng từ token' });
    }

    if (callerUsernameStr.toLowerCase() !== usernameStr.toLowerCase()) {
      // Kiểm tra quyền truy cập qua bảng share_file
      const pool = await connectDB();
      const result = await pool.request()
        .input('ownerUsername', sql.VarChar, usernameStr)
        .input('targetUsername', sql.VarChar, callerUsernameStr)
        .input('filePath', sql.VarChar, String(filePath).replace(/\\/g, '/'))
        .query(`
          SELECT 1 FROM share_file sf
          JOIN users owner ON sf.owner_id = owner.id
          JOIN users target ON sf.target_id = target.id
          WHERE owner.username = @ownerUsername
            AND target.username = @targetUsername
            AND sf.file_path = @filePath
        `);

      if (result.recordset.length === 0) {
        return res.status(403).json({ error: 'Bạn không có quyền tải file này (không được chia sẻ)' });
      }
    }

    // Kiểm tra đường dẫn file
    const absoluteFilePath = resolveSafeChildPath(userRootPath, filePath);

    // Chống Path Traversal: file phải nằm trong thư mục của user
    if (!absoluteFilePath) {
      return res.status(403).json({ error: 'Đường dẫn file không hợp lệ' });
    }

    if (!fs.existsSync(absoluteFilePath)) {
      return res.status(404).json({ error: 'File không tồn tại' });
    }

    // Tải file hoặc thư mục về máy người dùng
    if (fs.statSync(absoluteFilePath).isDirectory()) {
      // Nếu là thư mục, nén thành file zip tạm thời và gửi về
      const zip = new AdmZip();
      zip.addLocalFolder(absoluteFilePath);

      const os = require('os');
      const tempZipPath = path.join(os.tmpdir(), `${Date.now()}_${path.basename(absoluteFilePath)}.zip`);

      zip.writeZip(tempZipPath);

      return res.download(tempZipPath, `${path.basename(absoluteFilePath)}.zip`, (err) => {
        if (err) {
          console.error('Lỗi khi gửi file zip:', err);
        }
        // Xóa file zip tạm sau khi gửi xong (hoặc có lỗi)
        if (fs.existsSync(tempZipPath)) {
          fs.unlinkSync(tempZipPath);
        }
      });
    } else {
      // Đảm bảo đây là file
      if (!fs.statSync(absoluteFilePath).isFile()) {
        return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một file hoặc thư mục hợp lệ' });
      }

      // Tải file đơn lẻ
      return res.download(absoluteFilePath, path.basename(absoluteFilePath), (err) => {
        if (err) {
          console.error('Lỗi khi tải file:', err);
          if (!res.headersSent) {
            res.status(500).json({ error: 'Lỗi trong quá trình truyền file' });
          }
        }
      });
    }

  } catch (error: any) {
    console.error('[downloadFile] Lỗi 500:', error);
    if (!res.headersSent) {
      return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
    }
  }
};

// API đổi tên file
export const renameFile = (req: Request, res: Response) => {
  try {
    const { username, filePath, newFileName } = req.body;

    if (!username || !filePath || !newFileName) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, filePath, newFileName)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const absoluteFilePath = userRootPath ? resolveSafeChildPath(userRootPath, filePath) : null;

    // Chống Path Traversal
    if (!userRootPath || !absoluteFilePath || absoluteFilePath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file không hợp lệ' });
    }

    if (!fs.existsSync(absoluteFilePath)) {
      return res.status(404).json({ error: 'File không tồn tại' });
    }

    // Đảm bảo đây là file
    if (!fs.statSync(absoluteFilePath).isFile()) {
      return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một file' });
    }

    // Lấy thư mục chứa file hiện tại và tạo đường dẫn mới
    const directoryPath = path.dirname(absoluteFilePath);
    const safeNewFileName = sanitizeFileName(newFileName);

    if (!safeNewFileName) {
      return res.status(400).json({ error: 'Tên file mới không hợp lệ' });
    }
    if (isBlockedExecutable(safeNewFileName)) {
      return res.status(400).json({ error: 'Định dạng tệp thực thi không được phép sử dụng' });
    }

    const absoluteNewFilePath = resolveSafeChildPath(directoryPath, safeNewFileName);
    if (!absoluteNewFilePath || absoluteNewFilePath === directoryPath) {
      return res.status(400).json({ error: 'Tên file mới không hợp lệ' });
    }

    if (fs.existsSync(absoluteNewFilePath)) {
      return res.status(400).json({ error: 'Tên file mới đã tồn tại' });
    }

    fs.renameSync(absoluteFilePath, absoluteNewFilePath);

    return res.status(200).json({
      message: 'Đổi tên file thành công',
      data: {
        username,
        oldFilePath: filePath,
        newFileName: safeNewFileName
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// API đổi tên thư mục
export const renameFolder = (req: Request, res: Response) => {
  try {
    const { username, folderPath, newFolderName } = req.body;

    if (!username || !folderPath || !newFolderName) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, folderPath, newFolderName)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const absoluteFolderPath = userRootPath ? resolveSafeChildPath(userRootPath, folderPath) : null;

    // Chống Path Traversal
    if (!userRootPath || !absoluteFolderPath) {
      return res.status(403).json({ error: 'Đường dẫn thư mục không hợp lệ' });
    }

    // Không cho phép đổi tên thư mục gốc của user
    if (absoluteFolderPath === userRootPath) {
      return res.status(400).json({ error: 'Không thể đổi tên thư mục gốc của người dùng' });
    }

    if (!fs.existsSync(absoluteFolderPath)) {
      return res.status(404).json({ error: 'Thư mục không tồn tại' });
    }

    // Đảm bảo đây là thư mục
    if (!fs.statSync(absoluteFolderPath).isDirectory()) {
      return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một thư mục' });
    }

    // Lấy thư mục cha chứa thư mục hiện tại và tạo đường dẫn mới
    const directoryPath = path.dirname(absoluteFolderPath);
    const safeNewFolderName = sanitizeFileName(newFolderName);

    if (!safeNewFolderName) {
      return res.status(400).json({ error: 'Tên thư mục mới không hợp lệ' });
    }

    const absoluteNewFolderPath = resolveSafeChildPath(directoryPath, safeNewFolderName);
    if (!absoluteNewFolderPath || absoluteNewFolderPath === directoryPath) {
      return res.status(400).json({ error: 'Tên thư mục mới không hợp lệ' });
    }

    if (fs.existsSync(absoluteNewFolderPath)) {
      return res.status(400).json({ error: 'Tên thư mục mới đã tồn tại' });
    }

    fs.renameSync(absoluteFolderPath, absoluteNewFolderPath);

    return res.status(200).json({
      message: 'Đổi tên thư mục thành công',
      data: {
        username,
        oldFolderPath: folderPath,
        newFolderName: safeNewFolderName
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// API tìm kiếm file/thư mục theo tên
export const searchFiles = (req: Request, res: Response) => {
  try {
    const { username, keyword } = req.body;

    if (!username || !keyword) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, keyword)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    if (!userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn người dùng không hợp lệ' });
    }

    if (!fs.existsSync(userRootPath)) {
      return res.status(404).json({ error: 'Thư mục người dùng không tồn tại' });
    }

    const results: any[] = [];
    const searchKeyword = keyword.toLowerCase();

    // Hàm đệ quy duyệt qua các file và thư mục để tìm kiếm
    const searchInDirectory = (dirPath: string) => {
      const items = fs.readdirSync(dirPath, { withFileTypes: true });
      for (const item of items) {
        const itemPath = path.join(dirPath, item.name);

        // Tạo đường dẫn tương đối so với thư mục gốc của user
        // (Thay thế dấu backslash của Windows bằng xuyệt chuẩn '/' cho dễ dùng trên frontend)
        const relativePath = path.relative(userRootPath, itemPath).replace(/\\/g, '/');

        // Kiểm tra xem tên file hoặc thư mục có chứa từ khóa hay không
        if (item.name.toLowerCase().includes(searchKeyword)) {
          try {
            const stats = fs.statSync(itemPath);
            results.push({
              name: item.name,
              path: relativePath,
              type: item.isDirectory() ? 'folder' : 'file',
              size: item.isFile() ? stats.size : undefined, // Trả về undefined với thư mục
              createdAt: stats.birthtime,
              modifiedAt: stats.mtime
            });
          } catch (err) {
            // Bỏ qua file lỗi, tiếp tục tìm kiếm
          }
        }

        // Đệ quy nếu là thư mục (Dù thư mục đó có chứa từ khoá hay không, ta vẫn vào tìm tiếp)
        if (item.isDirectory()) {
          searchInDirectory(itemPath);
        }
      }
    };

    searchInDirectory(userRootPath);

    return res.status(200).json({
      message: 'Tìm kiếm thành công',
      data: {
        username,
        keyword,
        results
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// =====================================================================
// API chuyển đổi định dạng file (Universal Format Converter)
// =====================================================================

const libreConvertAsync = util.promisify(libre.convert);

// Nếu soffice không nằm trong PATH, có thể set biến môi trường SOFFICE_PATH trong .env
// Ví dụ: SOFFICE_PATH=C:\Program Files\LibreOffice\program\soffice.exe
if (process.env.SOFFICE_PATH) {
  (libre as any).soffice = process.env.SOFFICE_PATH;
}

// Danh sách định dạng được phép (whitelist) để tránh rủi ro bảo mại
const ALLOWED_IMAGE_FORMATS = ['jpg', 'jpeg', 'png', 'webp', 'bmp', 'tiff', 'gif', 'avif'];
const ALLOWED_VIDEO_FORMATS = ['mp4', 'mkv', 'avi', 'mov', 'wmv', 'flv', 'webm', 'm4v'];
const ALLOWED_AUDIO_FORMATS = ['mp3', 'wav', 'm4a', 'ogg', 'aac', 'flac', 'wma'];
const ALLOWED_DOCUMENT_FORMATS = ['pdf']; // LibreOffice chỉ hỗ trợ xuất sang PDF

const IMAGE_SOURCE_FORMATS = new Set(['jpg', 'jpeg', 'png', 'webp', 'bmp', 'tiff', 'gif', 'avif']);
const VIDEO_SOURCE_FORMATS = new Set(['mp4', 'mkv', 'avi', 'mov', 'wmv', 'flv', 'webm', 'm4v']);
const AUDIO_SOURCE_FORMATS = new Set(['mp3', 'wav', 'm4a', 'ogg', 'aac', 'flac', 'wma']);
const DOCUMENT_SOURCE_FORMATS = new Set(['docx', 'doc', 'xlsx', 'xls', 'pptx', 'ppt', 'odt', 'ods', 'odp']);

/**
 * Tạo đường dẫn output không bị trùng, tự động thêm hậu tố (1), (2)...
 */
const generateUniqueOutputPath = (dir: string, baseName: string, ext: string): string => {
  let outputPath = path.join(dir, `${baseName}.${ext}`);
  let counter = 1;
  while (fs.existsSync(outputPath)) {
    outputPath = path.join(dir, `${baseName} (${counter}).${ext}`);
    counter++;
  }
  return outputPath;
};

export const convertFile = async (req: Request, res: Response) => {
  try {
    const { username, filePath, targetFormat } = req.body;

    // --- Validate đầu vào ---
    if (!username || !filePath || !targetFormat) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, filePath, targetFormat)' });
    }

    // Làm sạch targetFormat: chỉ cho phép chữ và số, loại bỏ dấu chấm đầu tiên nếu có
    const cleanTargetFormat = (targetFormat as string).toLowerCase().replace(/^\./, '').trim();

    // Validate targetFormat chỉ là chữ/số, không chứa ký tự nguy hiểm
    if (!/^[a-z0-9]+$/.test(cleanTargetFormat)) {
      return res.status(400).json({ error: 'Định dạng đích không hợp lệ' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);
    const absoluteInputPath = userRootPath ? resolveSafeChildPath(userRootPath, filePath as string) : null;

    // Chống Path Traversal
    if (!userRootPath || !absoluteInputPath || absoluteInputPath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file không hợp lệ' });
    }

    if (!fs.existsSync(absoluteInputPath)) {
      return res.status(404).json({ error: 'File nguồn không tồn tại' });
    }

    if (!fs.statSync(absoluteInputPath).isFile()) {
      return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một file' });
    }

    // Lấy thông tin file nguồn
    const sourceExt = path.extname(absoluteInputPath).toLowerCase().replace('.', '');
    const sourceBaseName = path.basename(absoluteInputPath, path.extname(absoluteInputPath));
    const sourceDir = path.dirname(absoluteInputPath);

    // Tạo đường dẫn output không trùng lặp
    const outputPath = generateUniqueOutputPath(sourceDir, sourceBaseName, cleanTargetFormat);
    const relativeNewPath = path.relative(userRootPath, outputPath).replace(/\\/g, '/');
    const relativeOriginalPath = path.relative(userRootPath, absoluteInputPath).replace(/\\/g, '/');

    // --- Phân loại và gọi engine tương ứng ---

    if (IMAGE_SOURCE_FORMATS.has(sourceExt)) {
      // --- Engine Ảnh (Sharp) ---
      if (!ALLOWED_IMAGE_FORMATS.includes(cleanTargetFormat)) {
        return res.status(400).json({ error: `Không hỗ trợ chuyển đổi ảnh sang định dạng .${cleanTargetFormat}. Hỗ trợ: ${ALLOWED_IMAGE_FORMATS.join(', ')}` });
      }

      await sharp(absoluteInputPath)
        .toFormat(cleanTargetFormat as keyof sharp.FormatEnum)
        .toFile(outputPath);

    } else if (AUDIO_SOURCE_FORMATS.has(sourceExt) || VIDEO_SOURCE_FORMATS.has(sourceExt)) {
      // --- Engine Audio/Video (FFmpeg) ---
      const allowedMedia = [...ALLOWED_VIDEO_FORMATS, ...ALLOWED_AUDIO_FORMATS];
      if (!allowedMedia.includes(cleanTargetFormat)) {
        return res.status(400).json({ error: `Không hỗ trợ chuyển đổi media sang định dạng .${cleanTargetFormat}. Hỗ trợ: ${allowedMedia.join(', ')}` });
      }

      await new Promise<void>((resolve, reject) => {
        ffmpeg(absoluteInputPath)
          .toFormat(cleanTargetFormat)
          .on('end', () => resolve())
          .on('error', (err: Error) => reject(err))
          .save(outputPath);
      });

    } else if (DOCUMENT_SOURCE_FORMATS.has(sourceExt)) {
      // --- Engine Tài liệu (LibreOffice) ---
      if (!ALLOWED_DOCUMENT_FORMATS.includes(cleanTargetFormat)) {
        return res.status(400).json({ error: `Không hỗ trợ chuyển đổi tài liệu sang định dạng .${cleanTargetFormat}. Hiện chỉ hỗ trợ: pdf` });
      }

      const fileData = fs.readFileSync(absoluteInputPath);
      const convertedBuffer = await libreConvertAsync(fileData, '.pdf', undefined);
      fs.writeFileSync(outputPath, convertedBuffer);

    } else {
      return res.status(400).json({
        error: `Định dạng nguồn .${sourceExt} không được hỗ trợ`,
        supportedImageFormats: ALLOWED_IMAGE_FORMATS,
        supportedVideoFormats: ALLOWED_VIDEO_FORMATS,
        supportedAudioFormats: ALLOWED_AUDIO_FORMATS,
        supportedDocumentFormats: [...DOCUMENT_SOURCE_FORMATS]
      });
    }

    return res.status(200).json({
      message: 'Chuyển đổi thành công',
      data: {
        originalPath: relativeOriginalPath,
        newPath: relativeNewPath
      }
    });

  } catch (error: any) {
    // Dọn dẹp file output nếu quá trình convert thất bại giữa chừng
    return res.status(500).json({ error: 'Lỗi trong quá trình chuyển đổi', detail: error.message });
  }
};

// =====================================================================
// API Nén file/thư mục thành file .zip
// =====================================================================
export const compressFiles = (req: Request, res: Response) => {
  try {
    const { username, targetPath, zipName, items } = req.body;

    // Validate đầu vào
    if (!username || targetPath === undefined || !zipName || !Array.isArray(items) || items.length === 0) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, targetPath, zipName, items)' });
    }

    // Đảm bảo tên file zip kết thúc bằng .zip
    const safeZipName = sanitizeFileName(zipName.endsWith('.zip') ? zipName : `${zipName}.zip`);

    // Chống ký tự nguy hiểm trong tên file zip (chỉ cho phép chữ, số, dấu gạch ngang, gạch dưới, dấu chấm, space)
    if (!/^[\w\s\-\.]+\.zip$/i.test(safeZipName)) {
      return res.status(400).json({ error: 'Tên file zip không hợp lệ' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);

    // Validate targetPath (thư mục chứa file zip đầu ra)
    const absoluteTargetPath = userRootPath ? resolveSafeChildPath(userRootPath, targetPath) : null;
    if (!userRootPath || !absoluteTargetPath) {
      return res.status(403).json({ error: 'Đường dẫn targetPath không hợp lệ' });
    }

    if (!fs.existsSync(absoluteTargetPath) || !fs.statSync(absoluteTargetPath).isDirectory()) {
      return res.status(404).json({ error: 'Thư mục đích (targetPath) không tồn tại' });
    }

    const outputZipPath = path.join(absoluteTargetPath, safeZipName);

    // Tạo file zip mới
    const zip = new AdmZip();
    let addedCount = 0;

    for (const itemPath of items) {
      const absoluteItemPath = resolveSafeChildPath(userRootPath, itemPath);

      // Chống Path Traversal cho từng item
      if (!absoluteItemPath || absoluteItemPath === userRootPath) {
        continue; // Bỏ qua item không hợp lệ
      }

      if (!fs.existsSync(absoluteItemPath)) {
        continue; // Bỏ qua item không tồn tại
      }

      const stats = fs.statSync(absoluteItemPath);
      if (stats.isDirectory()) {
        // Thêm toàn bộ thư mục, giữ tên thư mục làm tên bên trong zip
        zip.addLocalFolder(absoluteItemPath, path.basename(absoluteItemPath));
      } else {
        // Thêm file đơn lẻ
        zip.addLocalFile(absoluteItemPath);
      }
      addedCount++;
    }

    if (addedCount === 0) {
      return res.status(400).json({ error: 'Không có item hợp lệ nào để nén' });
    }

    // Lưu file zip ra ổ cứng
    zip.writeZip(outputZipPath);

    // Trả về đường dẫn tương đối của file zip
    const relativeZipPath = path.relative(userRootPath, outputZipPath).replace(/\\/g, '/');

    return res.status(200).json({
      message: 'Nén file thành công',
      data: {
        zipFilePath: `/${relativeZipPath}`
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ khi nén file', detail: error.message });
  }
};

// =====================================================================
// API Giải nén file .zip
// =====================================================================
export const extractFile = (req: Request, res: Response) => {
  try {
    const { username, filePath, extractToPath } = req.body;

    // Validate đầu vào
    if (!username || !filePath || extractToPath === undefined) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (username, filePath, extractToPath)' });
    }

    const userRootPath = resolveSafeUserRoot(DATA_ROOT, username);

    // Validate đường dẫn file zip
    const absoluteZipPath = userRootPath ? resolveSafeChildPath(userRootPath, filePath) : null;
    if (!userRootPath || !absoluteZipPath || absoluteZipPath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file zip không hợp lệ' });
    }

    if (!fs.existsSync(absoluteZipPath)) {
      return res.status(404).json({ error: 'Không tìm thấy file zip' });
    }

    if (!fs.statSync(absoluteZipPath).isFile()) {
      return res.status(400).json({ error: 'Đường dẫn yêu cầu không trỏ tới một file' });
    }

    // Kiểm tra đúng định dạng .zip
    if (path.extname(absoluteZipPath).toLowerCase() !== '.zip') {
      return res.status(400).json({ error: 'File phải có định dạng .zip' });
    }

    // Validate đường dẫn đích giải nén
    const absoluteExtractPath = resolveSafeChildPath(userRootPath, extractToPath);
    if (!absoluteExtractPath) {
      return res.status(403).json({ error: 'Đường dẫn giải nén không hợp lệ' });
    }

    // Chống Zip Slip & chặn giải nén file thực thi nguy hiểm
    const zip = new AdmZip(absoluteZipPath);
    for (const entry of zip.getEntries()) {
      const safeEntryPath = resolveSafeChildPath(absoluteExtractPath, entry.entryName);
      if (!safeEntryPath) {
        return res.status(403).json({ error: 'File nén chứa đường dẫn leo thang thư mục (Zip Slip)' });
      }
      if (!entry.isDirectory && isBlockedExecutable(entry.entryName)) {
        return res.status(400).json({ error: `File nén chứa tệp thực thi bị chặn: ${path.basename(entry.entryName)}` });
      }
    }

    // Tạo thư mục đích nếu chưa có
    if (!fs.existsSync(absoluteExtractPath)) {
      fs.mkdirSync(absoluteExtractPath, { recursive: true });
    }

    // Thực hiện giải nén (tham số `true` để overwrite nếu có file trùng)
    zip.extractAllTo(absoluteExtractPath, true);

    // Trả về đường dẫn tương đối của thư mục đích
    const relativeExtractPath = path.relative(userRootPath, absoluteExtractPath).replace(/\\/g, '/');

    return res.status(200).json({
      message: 'Giải nén thành công',
      data: {
        extractPath: `/${relativeExtractPath}`
      }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ khi giải nén file', detail: error.message });
  }
};

// =====================================================================
// API Chia sẻ file (share_file)
// =====================================================================

// POST /api/data/share — Thêm bản ghi chia sẻ
export const shareFile = async (req: Request, res: Response) => {
  try {
    const { ownerUsername, targetUsername, filePath, permission } = req.body;

    if (!ownerUsername || !targetUsername || !filePath) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (ownerUsername, targetUsername, filePath)' });
    }

    if (String(ownerUsername).trim().toLowerCase() === String(targetUsername).trim().toLowerCase()) {
      return res.status(400).json({ error: 'Không thể chia sẻ file cho chính mình' });
    }

    const normalizedPermission = (permission && String(permission).toUpperCase() === 'WRITE') ? 'WRITE' : 'READ';

    const pool = await connectDB();

    // Lấy id của owner
    const ownerResult = await pool.request()
      .input('username', sql.VarChar(255), ownerUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (ownerResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng owner' });
    }
    const ownerId: number = ownerResult.recordset[0].id;

    // Kiểm tra file thực sự tồn tại trong thư mục của owner
    const userRootPath = resolveSafeUserRoot(DATA_ROOT, ownerUsername);
    const absoluteFilePath = userRootPath ? resolveSafeChildPath(userRootPath, filePath) : null;
    if (!userRootPath || !absoluteFilePath || absoluteFilePath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file không hợp lệ' });
    }
    if (!fs.existsSync(absoluteFilePath) || !fs.statSync(absoluteFilePath).isFile()) {
      return res.status(404).json({ error: 'File không tồn tại trong thư mục của owner' });
    }

    // Lấy id của target
    const targetResult = await pool.request()
      .input('username', sql.VarChar(255), targetUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (targetResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng được chia sẻ' });
    }
    const targetId: number = targetResult.recordset[0].id;

    // Chuẩn hoá file_path (dùng dấu /)
    const normalizedFilePath = path.relative(userRootPath, absoluteFilePath).replace(/\\/g, '/');

    // Thêm bản ghi hoặc cập nhật quyền nếu đã tồn tại
    await pool.request()
      .input('owner_id', sql.Int, ownerId)
      .input('target_id', sql.Int, targetId)
      .input('file_path', sql.VarChar(255), normalizedFilePath)
      .input('permission', sql.VarChar(50), normalizedPermission)
      .query(`
        IF NOT EXISTS (
          SELECT 1 FROM share_file
          WHERE owner_id = @owner_id AND target_id = @target_id AND file_path = @file_path
        )
        BEGIN
          INSERT INTO share_file (owner_id, target_id, file_path, permission)
          VALUES (@owner_id, @target_id, @file_path, @permission)
        END
        ELSE
        BEGIN
          UPDATE share_file
          SET permission = @permission
          WHERE owner_id = @owner_id AND target_id = @target_id AND file_path = @file_path
        END
      `);

    return res.status(201).json({
      message: 'Chia sẻ file thành công',
      data: { ownerUsername, targetUsername, filePath: normalizedFilePath, permission: normalizedPermission }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// DELETE /api/data/share — Xoá bản ghi chia sẻ
export const unshareFile = async (req: Request, res: Response) => {
  try {
    const { ownerUsername, targetUsername, filePath } = req.body;

    if (!ownerUsername || !targetUsername || !filePath) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (ownerUsername, targetUsername, filePath)' });
    }

    const pool = await connectDB();

    const ownerResult = await pool.request()
      .input('username', sql.VarChar(255), ownerUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (ownerResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng owner' });
    }
    const ownerId: number = ownerResult.recordset[0].id;

    const targetResult = await pool.request()
      .input('username', sql.VarChar(255), targetUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (targetResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng được chia sẻ' });
    }
    const targetId: number = targetResult.recordset[0].id;

    const normalizedFilePath = filePath.replace(/\\/g, '/').replace(/^\/+/, '');

    const deleteResult = await pool.request()
      .input('owner_id', sql.Int, ownerId)
      .input('target_id', sql.Int, targetId)
      .input('file_path', sql.VarChar(255), normalizedFilePath)
      .query(`
        DELETE FROM share_file
        WHERE owner_id = @owner_id AND target_id = @target_id AND file_path = @file_path
      `);

    if (deleteResult.rowsAffected[0] === 0) {
      return res.status(404).json({ error: 'Không tìm thấy bản ghi chia sẻ này' });
    }

    return res.status(200).json({
      message: 'Huỷ chia sẻ file thành công',
      data: { ownerUsername, targetUsername, filePath }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// PUT /api/data/share — Cập nhật file_path của bản ghi chia sẻ
export const updateShare = async (req: Request, res: Response) => {
  try {
    const { ownerUsername, targetUsername, oldFilePath, newFilePath } = req.body;

    if (!ownerUsername || !targetUsername || !oldFilePath || !newFilePath) {
      return res.status(400).json({ error: 'Thiếu thông tin bắt buộc (ownerUsername, targetUsername, oldFilePath, newFilePath)' });
    }

    const pool = await connectDB();

    const ownerResult = await pool.request()
      .input('username', sql.VarChar(255), ownerUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (ownerResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng owner' });
    }
    const ownerId: number = ownerResult.recordset[0].id;

    const targetResult = await pool.request()
      .input('username', sql.VarChar(255), targetUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (targetResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng được chia sẻ' });
    }
    const targetId: number = targetResult.recordset[0].id;

    // Kiểm tra file mới tồn tại trong thư mục của owner
    const userRootPath = resolveSafeUserRoot(DATA_ROOT, ownerUsername);
    const absoluteNewFilePath = userRootPath ? resolveSafeChildPath(userRootPath, newFilePath) : null;
    if (!userRootPath || !absoluteNewFilePath || absoluteNewFilePath === userRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file mới không hợp lệ' });
    }
    if (!fs.existsSync(absoluteNewFilePath) || !fs.statSync(absoluteNewFilePath).isFile()) {
      return res.status(404).json({ error: 'File mới không tồn tại trong thư mục của owner' });
    }

    const normalizedNewFilePath = path.relative(userRootPath, absoluteNewFilePath).replace(/\\/g, '/');

    const updateResult = await pool.request()
      .input('owner_id', sql.Int, ownerId)
      .input('target_id', sql.Int, targetId)
      .input('old_file_path', sql.VarChar(255), oldFilePath)
      .input('new_file_path', sql.VarChar(255), normalizedNewFilePath)
      .query(`
        UPDATE share_file
        SET file_path = @new_file_path
        WHERE owner_id = @owner_id AND target_id = @target_id AND file_path = @old_file_path
      `);

    if (updateResult.rowsAffected[0] === 0) {
      return res.status(404).json({ error: 'Không tìm thấy bản ghi chia sẻ cần cập nhật' });
    }

    return res.status(200).json({
      message: 'Cập nhật chia sẻ thành công',
      data: { ownerUsername, targetUsername, oldFilePath, newFilePath: normalizedNewFilePath }
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// GET /api/data/share/by-owner?ownerUsername=xxx&filePath=xxx
// Lấy danh sách những ai đang được chia sẻ file cụ thể của owner
// Nếu không truyền filePath → trả về tất cả file và người được chia sẻ
export const getSharedByOwner = async (req: Request, res: Response) => {
  try {
    const ownerUsername = req.query.ownerUsername as string;
    const filePath = req.query.filePath as string | undefined;

    if (!ownerUsername) {
      return res.status(400).json({ error: 'Thiếu tham số bắt buộc: ownerUsername' });
    }

    const pool = await connectDB();

    const ownerResult = await pool.request()
      .input('username', sql.VarChar(255), ownerUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (ownerResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng owner' });
    }
    const ownerId: number = ownerResult.recordset[0].id;

    const request = pool.request().input('owner_id', sql.Int, ownerId);

    let query = `
      SELECT
        sf.file_path,
        t.username AS targetUsername,
        ISNULL(sf.permission, 'READ') AS permission
      FROM share_file sf
      INNER JOIN users t ON sf.target_id = t.id
      WHERE sf.owner_id = @owner_id
    `;

    if (filePath) {
      const normalizedFilePath = filePath.replace(/\\/g, '/').replace(/^\/+/, '');
      query += ' AND sf.file_path = @file_path';
      request.input('file_path', sql.VarChar(255), normalizedFilePath);
    }

    query += ' ORDER BY sf.file_path, t.username';

    const result = await request.query(query);

    return res.status(200).json({
      message: 'Lấy danh sách file đang chia sẻ thành công',
      data: result.recordset
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// GET /api/data/share/to-me?targetUsername=xxx
// Lấy danh sách các file được chia sẻ đến target, kèm thông tin người chia sẻ
export const getSharedToMe = async (req: Request, res: Response) => {
  try {
    const targetUsername = req.query.targetUsername as string;

    if (!targetUsername) {
      return res.status(400).json({ error: 'Thiếu tham số bắt buộc: targetUsername' });
    }

    const pool = await connectDB();

    const targetResult = await pool.request()
      .input('username', sql.VarChar(255), targetUsername)
      .query('SELECT id FROM users WHERE username = @username');

    if (targetResult.recordset.length === 0) {
      return res.status(404).json({ error: 'Không tìm thấy người dùng' });
    }
    const targetId: number = targetResult.recordset[0].id;

    const result = await pool.request()
      .input('target_id', sql.Int, targetId)
      .query(`
        SELECT
          sf.file_path,
          o.username AS ownerUsername,
          ISNULL(sf.permission, 'READ') AS permission
        FROM share_file sf
        INNER JOIN users o ON sf.owner_id = o.id
        WHERE sf.target_id = @target_id
        ORDER BY o.username, sf.file_path
      `);

    return res.status(200).json({
      message: 'Lấy danh sách file được chia sẻ thành công',
      data: result.recordset
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};

// GET /api/data/file-info?owner=...&path=...
// Lấy thông tin file sau khi check quyền
export const getFileInfo = async (req: AuthRequest, res: Response) => {
  try {
    const ownerUsername = req.query.owner as string;
    const filePath = req.query.path as string;
    const currentUsername = getAuthenticatedUsername(req) || (req.query.caller as string) || '';

    if (!currentUsername) {
      return res.status(401).json({ error: 'Không xác định được người dùng' });
    }

    if (!ownerUsername || !filePath) {
      return res.status(400).json({ error: 'Thiếu owner hoặc path' });
    }

    const ownerRootPath = resolveSafeUserRoot(DATA_ROOT, ownerUsername);
    const absolutePath = ownerRootPath ? resolveSafeChildPath(ownerRootPath, filePath) : null;
    if (!ownerRootPath || !absolutePath || absolutePath === ownerRootPath) {
      return res.status(403).json({ error: 'Đường dẫn file không hợp lệ' });
    }

    let hasPermission = false;
    let permissionType = '';

    if (ownerUsername.toLowerCase() === currentUsername.toLowerCase()) {
      hasPermission = true;
      permissionType = 'OWNER';
    } else {
      const pool = await connectDB();
      const normalizedFilePath = String(filePath).replace(/\\/g, '/');
      // Check share
      const checkResult = await pool.request()
        .input('owner', sql.VarChar(255), ownerUsername)
        .input('target', sql.VarChar(255), currentUsername)
        .input('file_path', sql.VarChar(255), normalizedFilePath)
        .query(`
          SELECT sf.id, ISNULL(sf.permission, 'READ') AS permission
          FROM share_file sf
          INNER JOIN users o ON sf.owner_id = o.id
          INNER JOIN users t ON sf.target_id = t.id
          WHERE o.username = @owner AND t.username = @target AND sf.file_path = @file_path
        `);
      if (checkResult.recordset.length > 0) {
        hasPermission = true;
        permissionType = checkResult.recordset[0].permission || 'READ';
      }
    }

    if (!hasPermission) {
      return res.status(403).json({ error: 'Không có quyền truy cập file này' });
    }

    if (!fs.existsSync(absolutePath)) {
      return res.status(404).json({ error: 'File không tồn tại' });
    }

    const stats = fs.statSync(absolutePath);
    if (!stats.isFile()) {
      return res.status(400).json({ error: 'Đường dẫn không phải là file' });
    }

    return res.status(200).json({
      fileName: path.basename(absolutePath),
      size: stats.size,
      ownerUsername: ownerUsername,
      filePath: filePath,
      permission: permissionType
    });

  } catch (error: any) {
    return res.status(500).json({ error: 'Lỗi máy chủ', detail: error.message });
  }
};
