package com.fss.backend.backup;

import java.util.List;

/** Texts placed inside the archives, for the shop owner (hence Vietnamese). */
final class BackupGuides {
    private BackupGuides() {
    }

    static String database(String databaseName) {
        return """
                BẢN SAO LƯU DATABASE - THE POCKET SHOES

                File này chứa thông tin khách hàng, đơn hàng và tài khoản quản trị (mật khẩu đã mã hoá).
                Hãy cất ở nơi riêng tư, không gửi cho người khác.

                Kiểm tra: bản sao đầy đủ luôn có file manifest.json (ghi số bản ghi của từng bảng).

                KHÔI PHỤC
                1. Cài MongoDB Database Tools: https://www.mongodb.com/docs/database-tools/installation/
                2. Giải nén file zip, mở terminal tại thư mục vừa giải nén.
                3. Nên tải một bản sao lưu mới của database hiện tại trước khi ghi đè.
                4. Chạy lệnh sau, thay <MONGODB_URI> bằng chuỗi kết nối MongoDB:

                   mongorestore --uri="<MONGODB_URI>" --db=%1$s --drop dump/%1$s

                CẢNH BÁO: --drop xoá dữ liệu hiện có của từng bảng rồi thay bằng dữ liệu trong bản sao.
                Mọi thay đổi sau thời điểm sao lưu (kể cả đơn hàng mới) sẽ mất.

                Phiên đăng nhập không được sao lưu: khôi phục xong hãy đăng nhập lại trang quản trị.
                Ảnh nằm ở bản sao lưu ảnh riêng, file này chỉ có đường dẫn ảnh.
                """.formatted(databaseName);
    }

    /** {@code month} is {@code yyyy-MM} for a backup of one month, {@code null} for every image. */
    static String images(String month) {
        String scope = month == null ? "Bản này gồm toàn bộ ảnh." : "Bản này chỉ gồm ảnh tải lên trong tháng "
                + ImageMonth.label(month) + ", không phải toàn bộ ảnh.";
        return """
                BẢN SAO LƯU ẢNH - THE POCKET SHOES

                %s

                Kiểm tra: bản sao đầy đủ luôn có file manifest.json (ghi số ảnh và số ảnh thiếu).
                Nếu có file ANH-BI-THIEU.txt thì những ảnh ghi trong đó không nằm trong bản sao này.

                KHÔI PHỤC LÊN CLOUDFLARE R2
                1. Cài rclone (https://rclone.org/downloads/) và tạo remote tên r2 theo hướng dẫn:
                   https://developers.cloudflare.com/r2/examples/rclone/
                2. Giải nén file zip, mở terminal tại thư mục vừa giải nén.
                3. Chạy lệnh sau, thay <TEN_BUCKET> bằng tên bucket. Lệnh chỉ thêm ảnh còn thiếu hoặc khác,
                   không xoá ảnh nào:

                   rclone copy files r2:<TEN_BUCKET>/files --progress \\
                     --header-upload "Cache-Control: public, max-age=31536000, immutable"

                Giữ nguyên tên thư mục và tên file: database tham chiếu ảnh theo đúng các đường dẫn này.
                """.formatted(scope);
    }

    static String missingImages(List<String> missing, List<String> failed) {
        StringBuilder text = new StringBuilder();
        section(text, "Database có ghi nhưng kho ảnh không có file (cần tải lại ảnh trong trang quản trị):", missing);
        section(text, "Đọc bị lỗi, hãy tạo lại bản sao lưu ảnh sau ít phút:", failed);
        return text.toString();
    }

    private static void section(StringBuilder text, String title, List<String> paths) {
        if (paths.isEmpty()) return;
        text.append(title).append('\n');
        paths.forEach(path -> text.append("files/").append(path).append('\n'));
        text.append('\n');
    }
}
