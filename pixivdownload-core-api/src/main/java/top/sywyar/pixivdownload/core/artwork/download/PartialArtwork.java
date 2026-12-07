package top.sywyar.pixivdownload.core.artwork.download;

import top.sywyar.pixivdownload.core.download.DownloadProgressBudget;

import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.core.asset.ArtworkMediaManifest;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageAccess;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.pixiv.filename.PixivWorkFileNameFormatter;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.StringJoiner;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 未完成选页的布局及各原始页索引上已发布的输出。
 * @param artworkId 插画作品 ID
 * @param folder 作品目录的绝对路径
 * @param totalPages 来源作品的总页数
 * @param template 生成文件名时使用的模板
 * @param maxLength 文件名长度上限
 * @param outputSettings 续传时比对的输出设置
 * @param sourceRevision 来源作品的修订指纹
 * @param baseNames 按原始页序排列的文件名，不含扩展名
 * @param media 已保存页面的媒体清单，以原始页索引为键
 * @param fingerprints 已保存页面的文件指纹，以原始页索引为键
 */
public record PartialArtwork(long artworkId, String folder, int totalPages, String template, int maxLength,
                             String outputSettings, String sourceRevision, List<String> baseNames,
                             Map<Integer, ArtworkMediaManifest> media, Map<Integer, String> fingerprints) {
    /**
     * 校验选页布局并保存各页的不可变快照。
     * @param artworkId 插画作品 ID
     * @param folder 作品目录的绝对路径
     * @param totalPages 来源作品的总页数
     * @param template 生成文件名时使用的模板
     * @param maxLength 文件名长度上限
     * @param outputSettings 续传时比对的输出设置
     * @param sourceRevision 来源作品的修订指纹
     * @param baseNames 按原始页序排列的文件名，不含扩展名
     * @param media 已保存页面的媒体清单，以原始页索引为键
     * @param fingerprints 已保存页面的文件指纹，以原始页索引为键
     */
    public PartialArtwork {
        baseNames = List.copyOf(baseNames);
        media = Map.copyOf(media);
        fingerprints = Map.copyOf(fingerprints);
        if (totalPages <= 0 || baseNames.size() != totalPages || !Path.of(folder).isAbsolute()
                || !baseNames.equals(PixivWorkFileNameFormatter.normalizeProvidedBaseNames(baseNames, totalPages, artworkId))
                || media.keySet().stream().anyMatch(page -> page < 0 || page >= totalPages))
            throw new IllegalArgumentException("Invalid partial artwork layout");
    }

    /**
     * 上传时间和按顺序排列的全部原图 URL 也能反映选页范围以外的变化。
     * @param urls 按原始页序排列的 URL
     * @param uploadDate 来源上传日期
     * @return 来源版本的 SHA-256 指纹
     */
    public static String sourceRevision(List<String> urls, String uploadDate) {
        var digest = sha256();
        if (uploadDate != null) digest.update(uploadDate.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        for (String url : urls) {
            digest.update(url.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * 按清单中的扩展名顺序保存。读取可能损坏的文件前先检查长度。
     * @param stem 不含扩展名的文件路径
     * @param manifest 该页的产物清单
     * @return 按清单顺序排列的文件长度与 SHA-256 摘要
     * @throws IOException 文件无法读取或为空
     */
    public static String fingerprint(Path stem, ArtworkMediaManifest manifest) throws IOException {
        var result = new StringJoiner(",");
        for (String ext : manifest.extensions()) {
            result.add(fingerprintFile(stem.resolveSibling(stem.getFileName() + "." + ext), null));
        }
        if (manifest.thumbnailOwned()) result.add(fingerprintFile(stem.resolveSibling(stem.getFileName() + "_thumb.jpg"), null));
        return result.toString();
    }

    private static String fingerprintFile(Path file, WorkStorageAccess storage) throws IOException {
        String stamp = observeFile(file, storage);
        if (stamp.startsWith("0:")) throw new IOException("Empty artwork output");
        return stamp;
    }

    private static WorkStorageReference registered(Path file, WorkStorageAccess storage) {
        return storage == null ? null : storage.registered(file).orElse(null);
    }

    private static String observeFile(Path file, WorkStorageAccess storage) throws IOException {
        return observeFile(file, storage, -1, null);
    }

    private static String observeFile(Path file, WorkStorageAccess storage, long expectedLength, String page) throws IOException {
        var digest = sha256();
        var reference = registered(file, storage);
        String key = storage == null ? "download.checksum.staged" : "download.checksum.saved";
        String name = file.getFileName().toString();
        String extension = name.substring(name.lastIndexOf('.') + 1).toUpperCase(java.util.Locale.ROOT);
        String detail = page == null ? extension : page + " · " + extension;
        try {
            OutputStream sink = new DigestOutputStream(OutputStream.nullOutputStream(), digest);
            if (DownloadStepProgress.CURRENT.isBound()) {
                long length = expectedLength;
                if (length < 0) {
                    new DownloadStepProgress("common", key, detail, DownloadStepProgress.Unit.BYTES, 0, 0).report();
                    length = reference == null ? Files.size(file) : storage.stat(reference).orElseThrow(
                            () -> new java.nio.file.NoSuchFileException(file.toString())).length();
                }
                sink = DownloadStepProgress.measureBytes(sink, "common", key, detail, length);
            }
            try (var input = reference == null ? Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS) : storage.open(reference)) {
                long size = input.transferTo(sink);
                return size + ":" + HexFormat.of().formatHex(digest.digest());
            }
        } finally {
            DownloadStepProgress.clear();
        }
    }

    /**
     * 同布局续传前观察到的登记文件。未登记、已丢失的目标只能新建。
     * @param observedHashes 允许替换的已有登记文件及发布前必须再次匹配的 SHA-256
     * @param verifiedFiles 内容仍匹配原登记，可在本次不再输出时移除的文件
     * @param preserveThumbnail 已存在用户或归属未经证实的缩略图，应原样保留并从新登记排除
     */
    public record PageRepair(Map<Path, String> observedHashes, Set<Path> verifiedFiles, boolean preserveThumbnail) {
        /**
         * 保存发布前的文件校验条件，复制文件名和摘要集合。
         * @param observedHashes 可替换文件及其观察到的 SHA-256
         * @param verifiedFiles 仍匹配原登记的文件
         * @param preserveThumbnail 是否保留已存在的缩略图
         */
        public PageRepair {
            observedHashes = Map.copyOf(observedHashes);
            verifiedFiles = Set.copyOf(verifiedFiles);
        }
    }

    /**
     * 在开始下载该页前记录可替换文件的内容。登记的媒体格式可修复损坏；
     * 已存在的缩略图只在原记录含有匹配摘要时重新发布。
     * @param page 待修复的原始页索引
     * @return 该页发布时的校验条件
     * @throws IOException 无法读取现有文件
     */
    public PageRepair observeRepair(int page) throws IOException {
        return observeRepair(page, null);
    }

    /**
     * 通过已登记的存储位置核对待修复页面，保留既有路径和摘要约束。
     * @param page 待修复页
     * @param storage 作品存储读取端口，可为空
     * @return 修复时应复核的文件和摘要
     * @throws IOException 无法读取已登记文件
     */
    public PageRepair observeRepair(int page, WorkStorageAccess storage) throws IOException {
        var observed = new java.util.HashMap<Path, String>();
        var verified = new java.util.HashSet<Path>();
        var previous = media.get(page);
        Path stem = Path.of(folder).resolve(baseNames.get(page));
        Path thumbnail = stem.resolveSibling(stem.getFileName() + "_thumb.jpg");
        boolean preserveThumbnail = registered(thumbnail, storage) != null || !Files.notExists(thumbnail, LinkOption.NOFOLLOW_LINKS);
        if (previous != null) {
            String[] stamps = fingerprints.getOrDefault(page, "").split(",", -1);
            int formats = previous.extensions().size();
            for (int index = 0; index < formats; index++) {
                Path file = stem.resolveSibling(stem.getFileName() + "." + previous.extensions().get(index));
                var reference = registered(file, storage);
                boolean readable = reference == null ? Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        : storage.stat(reference).isPresent();
                if (!readable) continue;
                String stamp = observeFile(file, storage);
                observed.put(file, stamp.substring(stamp.indexOf(':') + 1));
                if (index < stamps.length && stamp.equals(stamps[index])) verified.add(file);
            }
            if (previous.thumbnailOwned() && stamps.length == formats + 1 && matchesSize(thumbnail, stamps[formats], storage)
                    && stamps[formats].equals(fingerprintFile(thumbnail, storage))) {
                observed.put(thumbnail, stamps[formats].substring(stamps[formats].indexOf(':') + 1));
                verified.add(thumbnail);
                preserveThumbnail = false;
            }
        }
        return new PageRepair(observed, verified, preserveThumbnail);
    }

    /**
     * 重建时分别核对每个已登记文件，某个副本丢失或被改写不撤销其它副本的归属。
     * @return 可替换的路径及发布前需复核的 SHA-256
     * @throws IOException 无法读取文件信息或内容
     */
    public Map<Path, String> verifiedOutputs() throws IOException {
        return verifiedOutputs(null);
    }

    /**
     * 核对本地或对象存储中已登记的输出，供整部重建时复核。
     * @param storage 作品存储读取端口，可为空
     * @return 可替换的路径及 SHA-256
     * @throws IOException 无法读取文件或对象
     */
    public Map<Path, String> verifiedOutputs(WorkStorageAccess storage) throws IOException {
        var files = new java.util.HashMap<Path, String>();
        for (var page : media.entrySet()) {
            var manifest = page.getValue();
            String base = baseNames.get(page.getKey());
            String expected = fingerprints.get(page.getKey());
            if (expected == null) continue;
            String[] stamps = expected.split(",", -1);
            int formats = manifest.extensions().size();
            if (stamps.length != formats && !(manifest.thumbnailOwned() && stamps.length == formats + 1)) continue;
            for (int index = 0; index < stamps.length; index++) {
                String suffix = index == formats ? "_thumb.jpg" : "." + manifest.extensions().get(index);
                Path file = Path.of(folder).resolve(base + suffix);
                if (matchesSize(file, stamps[index], storage) && stamps[index].equals(fingerprintFile(file, storage)))
                    files.put(file, stamps[index].substring(stamps[index].indexOf(':') + 1));
            }
            // 旧指纹只涵盖媒体格式；已明确记录的缩略图沿用原归属。
            if (manifest.thumbnailOwned() && stamps.length == formats) {
                Path thumb = Path.of(folder).resolve(base + "_thumb.jpg");
                var reference = registered(thumb, storage);
                boolean readable = reference == null ? Files.isRegularFile(thumb, LinkOption.NOFOLLOW_LINKS)
                        : storage.stat(reference).isPresent();
                if (readable) {
                    String stamp = fingerprintFile(thumb, storage);
                    files.put(thumb, stamp.substring(stamp.indexOf(':') + 1));
                }
            }
        }
        return files;
    }

    private static boolean matchesSize(Path file, String stamp, WorkStorageAccess storage) throws IOException {
        var reference = registered(file, storage);
        long size = reference != null ? storage.stat(reference).map(WorkStorageMetadata::length).orElse(0L)
                : Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? Files.size(file) : 0;
        return size > 0 && (stamp == null || stamp.startsWith(size + ":"));
    }

    /**
     * 找到一个已登记且仍可定位的产物，以便补页沿用原存储位置。
     * @param storage 作品存储读取端口
     * @return 已登记的文件路径
     */
    public java.util.Optional<Path> existingOutput(WorkStorageAccess storage) {
        Path directory = Path.of(folder);
        for (var page : media.entrySet()) {
            String base = baseNames.get(page.getKey());
            for (String ext : page.getValue().extensions()) {
                Path file = directory.resolve(base + "." + ext);
                if (registered(file, storage) != null || Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    return java.util.Optional.of(file);
            }
        }
        return java.util.Optional.empty();
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /**
     * 列出现有输出。续传时还要核对摘要，才能将该页计为完成。
     * @return 按原始页索引排列的现有文件名
     * @throws IOException 读取文件信息失败
     */
    public Map<Integer, List<String>> availableFiles() throws IOException {
        return availableFiles(null);
    }

    /**
     * 按记录的存储位置列出可读的已保存页。
     * @param storage 作品存储读取端口，可为空
     * @return 按原始页索引排列的文件名
     * @throws IOException 无法读取文件或对象
     */
    public Map<Integer, List<String>> availableFiles(WorkStorageAccess storage) throws IOException {
        return availableFiles(media.keySet(), false, storage);
    }

    /**
     * 验证文件摘要后列出可以续用的页面。
     * @return 通过验证的页面及其输出文件名
     * @throws IOException 无法读取文件信息或内容
     */
    public Map<Integer, List<String>> verifiedFiles() throws IOException {
        return verifiedFiles(media.keySet());
    }

    /** 仅校验本次请求的页，完整登记前调用无参数版本验证全部产物。
     * @param pages 本次请求的原始页索引
     * @return 已验证的输出文件
     * @throws IOException 无法读取文件信息或内容
     */
    public Map<Integer, List<String>> verifiedFiles(Set<Integer> pages) throws IOException {
        return verifiedFiles(pages, null);
    }

    /**
     * 校验实际存储中的指定页，重用本地或对象存储中的合格产物。
     * @param pages 原始页索引
     * @param storage 作品存储读取端口，可为空
     * @return 摘要匹配的页面及其文件名
     * @throws IOException 无法读取已有产物
     */
    public Map<Integer, List<String>> verifiedFiles(Set<Integer> pages, WorkStorageAccess storage) throws IOException {
        return availableFiles(pages, true, storage);
    }

    /**
     * Verify previous remote outputs before uploading any new page. A matching storage version
     * lets the completion check reuse the result without reading the object body again.
     * @param storage storage holding the recorded files
     * @return verified versions by registered path
     * @throws IOException if a read fails
     */
    public Map<Path, WorkStorageMetadata> checkRemoteVersions(WorkStorageAccess storage) throws IOException {
        var versions = new java.util.HashMap<Path, WorkStorageMetadata>();
        for (var entry : media.entrySet()) {
            int page = entry.getKey();
            var names = new java.util.ArrayList<String>();
            String base = baseNames.get(page);
            for (var ext : entry.getValue().extensions()) names.add(base + "." + ext);
            String fingerprint = fingerprints.get(page);
            if (fingerprint == null) continue;
            var stamps = fingerprint.split(",", -1);
            if (entry.getValue().thumbnailOwned() && stamps.length == names.size() + 1) names.add(base + "_thumb.jpg");
            if (stamps.length != names.size()) continue;
            for (int i = 0; i < names.size(); i++) {
                var file = Path.of(folder).resolve(names.get(i));
                var ref = registered(file, storage);
                if (ref == null || ref.location().equals(WorkStorageReference.FILESYSTEM)) continue;
                var version = storage.stat(ref).orElse(null);
                if (version != null && stamps[i].startsWith(version.length() + ":")
                        && stamps[i].equals(observeFile(file, storage, version.length(), (page + 1) + "/" + totalPages)))
                    versions.put(file, version);
            }
        }
        return versions;
    }

    /** Check the current publication without downloading freshly verified or explicitly unchecked uploads again.
     * @param pages pages to validate
     * @param checkedRemote previously verified versions, or null for ordinary existing-file verification
     * @param freshPages pages uploaded in this attempt
     * @param storage storage holding the recorded files
     * @return available outputs by page
     * @throws IOException if a storage read fails
     */
    public Map<Integer, List<String>> publishedFiles(Set<Integer> pages, Set<Integer> freshPages, Map<Path, WorkStorageMetadata> checkedRemote, WorkStorageAccess storage) throws IOException {
        return availableFiles(pages, true, storage, freshPages, checkedRemote);
    }

    private Map<Integer, List<String>> availableFiles(Set<Integer> pages, boolean verify, WorkStorageAccess storage) throws IOException {
        return availableFiles(pages, verify, storage, Set.of(), null);
    }

    private Map<Integer, List<String>> availableFiles(Set<Integer> pages, boolean verify, WorkStorageAccess storage,
                                                       Set<Integer> freshPages, Map<Path, WorkStorageMetadata> checkedRemote) throws IOException {
        var files = new TreeMap<Integer, List<String>>();
        var budget = DownloadProgressBudget.CURRENT.isBound() ? DownloadProgressBudget.CURRENT.get() : null;
        for (int page : pages) {
            var pageBudget = budget == null ? null : budget.child(1, pages.size());
            var manifest = media.get(page);
            if (manifest == null) continue;
            String name = baseNames.get(page);
            var outputs = manifest.extensions().stream().map(ext -> name + "." + ext).toList();
            String expected = fingerprints.get(page);
            if (verify && expected == null) continue;
            String[] stamps = expected == null ? null : expected.split(",", -1);
            boolean hasThumbnailStamp = manifest.thumbnailOwned() && stamps != null && stamps.length == outputs.size() + 1;
            if (stamps != null && stamps.length != outputs.size() && !hasThumbnailStamp) continue;
            String pageDetail = (page + 1) + "/" + totalPages;
            int count = outputs.size() + (hasThumbnailStamp ? 1 : 0);
            boolean valid = true;
            try {
                for (int i = 0; i < count; i++) {
                    if (DownloadStepProgress.CURRENT.isBound())
                        new DownloadStepProgress("common", "download.checksum.size", pageDetail,
                                DownloadStepProgress.Unit.COUNT, i, count).report();
                    Path file = Path.of(folder).resolve(i < outputs.size() ? outputs.get(i) : name + "_thumb.jpg");
                    if (!matchesSize(file, stamps == null ? null : stamps[i], storage)) { valid = false; break; }
                }
                if (valid && DownloadStepProgress.CURRENT.isBound())
                    new DownloadStepProgress("common", "download.checksum.size", pageDetail,
                            DownloadStepProgress.Unit.COUNT, count, count).report();
            } finally {
                DownloadStepProgress.clear();
            }
            if (!valid) continue;
            if (verify) {
                for (int i = 0; i < stamps.length; i++) {
                    Path file = Path.of(folder).resolve(i < outputs.size() ? outputs.get(i) : name + "_thumb.jpg");
                    // matchesSize already checked the stored length prefix against the current object.
                    var ref = registered(file, storage);
                    boolean remote = ref != null && !ref.location().equals(WorkStorageReference.FILESYSTEM);
                    if (remote && checkedRemote != null && !freshPages.contains(page)) {
                        var version = checkedRemote.get(file);
                        if (version == null || storage.stat(ref).filter(version::equals).isEmpty()) { valid = false; break; }
                        continue;
                    }
                    if (remote && freshPages.contains(page) && WorkUploadProgress.CURRENT.isBound()) {
                        var tracker = WorkUploadProgress.CURRENT.get();
                        if (!tracker.verifyAfterUpload() || tracker.verifiedUpload(ref, stamps[i].substring(stamps[i].indexOf(':') + 1))) continue;
                    }
                    long length = Long.parseLong(stamps[i].substring(0, stamps[i].indexOf(':')));
                    var readBudget = pageBudget == null ? null : pageBudget.child(1, count);
                    String observed = readBudget == null ? observeFile(file, storage, length, pageDetail)
                            : readBudget.measuring(() -> observeFile(file, storage, length, pageDetail));
                    if (!stamps[i].equals(observed)) { valid = false; break; }
                }
                if (!valid) continue;
            }
            if (pageBudget != null) pageBudget.finish();
            files.put(page, outputs);
        }
        return files;
    }
}
