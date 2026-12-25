package com.fss.backend.backup;

import com.fss.backend.file.FileDocument;

import java.time.YearMonth;
import java.time.ZoneId;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The month ({@code yyyy-MM}) an image is filed under, for backups of a single month. */
final class ImageMonth {
    /** What the API accepts as a month. */
    static final String PATTERN = "\\d{4}-(0[1-9]|1[0-2])";
    /** Upload folders: {@code yyyy/MM/dd/} today, {@code yyyy-MM-dd/} for older files. */
    private static final Pattern FOLDER = Pattern.compile("^(\\d{4})[-/](0[1-9]|1[0-2])[-/]\\d{2}/");

    private ImageMonth() {
    }

    /**
     * The upload folder decides, because that is the month the owner sees in the bucket and in the archive. Files kept
     * elsewhere fall back to their creation time in the shop's time zone; {@code null} when neither is known.
     */
    static String of(FileDocument file, ZoneId zone) {
        if (file.path() != null) {
            Matcher folder = FOLDER.matcher(file.path());
            if (folder.find()) return folder.group(1) + "-" + folder.group(2);
        }
        return file.createdAt() == null ? null : YearMonth.from(file.createdAt().atZone(zone)).toString();
    }

    /** {@code 2026-12} as {@code 12/2026}, the way the owner reads it. */
    static String label(String month) {
        return month.substring(5) + "/" + month.substring(0, 4);
    }
}
