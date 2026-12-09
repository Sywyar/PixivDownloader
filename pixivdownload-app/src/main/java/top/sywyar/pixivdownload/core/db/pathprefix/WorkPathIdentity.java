package top.sywyar.pixivdownload.core.db.pathprefix;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.util.Locale;

/** Compares logical work addresses against their target filesystem. */
public final class WorkPathIdentity {
    private WorkPathIdentity() {}

    public static Path destination(Path file) {
        Path parent = file.getParent();
        return parent == null ? file : PathPrefixTransfer.existingParent(parent).resolve(file.getFileName());
    }

    public static String bucket(Path target) {
        // Include length-changing Unicode folds in the candidate set. Only the filesystem decides equality.
        StringBuilder folded = new StringBuilder();
        target.toString().codePoints().map(Character::toUpperCase).map(Character::toLowerCase).forEach(folded::appendCodePoint);
        return Normalizer.normalize(folded.toString().toUpperCase(Locale.ROOT), Normalizer.Form.NFD) + '\0';
    }

    public static boolean sameDestination(Path first, Path second) throws IOException {
        if (first.toString().equals(second.toString())) return true;
        if (!first.getRoot().equals(second.getRoot()) || first.getNameCount() != second.getNameCount()) return false;
        Path directory = first.getRoot();
        for (int i = 0; i < first.getNameCount(); i++) {
            String a = first.getName(i).toString(), b = second.getName(i).toString();
            if (!a.equals(b) && !sameEntry(directory, a, b)) return false;
            directory = directory.resolve(a);
        }
        return true;
    }

    private static boolean sameEntry(Path dir, String a, String b) throws IOException {
        boolean first = exists(dir.resolve(a)), second = exists(dir.resolve(b));
        if (first != second) return false;
        if (first) {
            // Windows Path.equals ignores case even for a case-sensitive directory. Compare directory entries.
            return !bothListed(dir, a, b) && Files.isSameFile(dir.resolve(a), dir.resolve(b));
        }
        while (dir != null && !exists(dir)) dir = dir.getParent();
        if (dir == null) throw new IOException("No accessible ancestor for case comparison");
        // Neither name exists yet. Test these two spellings in the same directory without occupying either name.
        if (a.chars().allMatch(c -> c < 128) && b.chars().allMatch(c -> c < 128) && a.equalsIgnoreCase(b)) {
            Path probe = Files.createTempFile(dir, ".pixiv-case-", ".tmp");
            try { return exists(dir.resolve(probe.getFileName().toString().toUpperCase(Locale.ROOT))); }
            finally { Files.delete(probe); }
        }
        // A private child inherits directory case rules and leaves the full component length available.
        Path scratch = Files.createTempDirectory(dir, ".pixiv-case-");
        try {
            Path probe = Files.createFile(scratch.resolve(a));
            try { return exists(scratch.resolve(b)); }
            finally { Files.delete(probe); }
        } finally { Files.delete(scratch); }
    }

    public static boolean exists(Path path) throws IOException {
        try { Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); return true; }
        catch (NoSuchFileException absent) { return false; }
    }

    private static boolean bothListed(Path directory, String a, String b) throws IOException {
        boolean first = false, second = false;
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                first |= name.equals(a);
                second |= name.equals(b);
                if (first && second) return true;
            }
        }
        return false;
    }

}
