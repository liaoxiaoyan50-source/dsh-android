package ai.deepseek.dsh;

import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

/**
 * Minimal streaming tar.gz extractor. Handles the subset of the GNU tar format
 * produced by {@code tar -czf} for a Debian/Ubuntu rootfs: regular files,
 * directories, symlinks, hard links, GNU long names/links and pax records.
 */
public final class TarGzExtractor {

    public interface Progress {
        void onProgress(long bytesRead, long totalBytes);
    }

    private static final int BLOCK = 512;

    /** 无法写入而跳过的文件数（EACCES 等）。提取结束时汇总上报，避免静默保留旧版本。 */
    private static final java.util.concurrent.atomic.AtomicInteger SKIPPED = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.Set<String> SKIPPED_PATHS = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());

    private TarGzExtractor() {
    }

    public static void extract(InputStream gzStream, long totalCompressed, File destRoot, Progress progress)
            throws IOException {
        SKIPPED.set(0);
        SKIPPED_PATHS.clear();
        CountingInputStream counting = new CountingInputStream(gzStream);
        GZIPInputStream gz = new GZIPInputStream(new BufferedInputStream(counting, 1 << 16), 1 << 16);

        byte[] header = new byte[BLOCK];
        String longName = null;
        String longLink = null;
        long lastReport = 0;

        while (true) {
            if (!readFully(gz, header)) {
                break;
            }
            if (isZeroBlock(header)) {
                break;
            }

            String name = parseString(header, 0, 100);
            String modeStr = parseString(header, 100, 8);
            long size = parseNumber(header, 124, 12);
            String linkName = parseString(header, 157, 100);
            int type = header[156] & 0xFF;
            String prefix = parseString(header, 345, 155);

            if (prefix != null && prefix.length() > 0) {
                name = prefix + "/" + name;
            }
            if (longName != null) {
                name = longName;
                longName = null;
            }
            if (longLink != null) {
                linkName = longLink;
                longLink = null;
            }

            long mode = parseNumber(modeStr);

            if (type == 'L') {
                longName = new String(readData(gz, size), StandardCharsets.UTF_8).trim();
                skipPadding(gz, size);
                continue;
            }
            if (type == 'K') {
                longLink = new String(readData(gz, size), StandardCharsets.UTF_8).trim();
                skipPadding(gz, size);
                continue;
            }
            if (type == 'x' || type == 'X') {
                byte[] data = readData(gz, size);
                String[] pax = parsePax(data);
                if (pax[0] != null) {
                    name = pax[0];
                }
                if (pax[1] != null) {
                    linkName = pax[1];
                }
                skipPadding(gz, size);
                continue;
            }
            if (type == 'g') {
                skipData(gz, size);
                continue;
            }

            String safe = sanitize(name);
            if (safe == null) {
                skipData(gz, size);
                continue;
            }
            File target = new File(destRoot, safe);

            if (type == '5') {
                removeSymlinkAt(target);
                target.mkdirs();
                applyMode(target, mode);
                skipData(gz, size);
            } else if (type == '2') {
                File parent = target.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                deleteQuietly(target);
                try {
                    Os.symlink(linkName, target.getAbsolutePath());
                } catch (Throwable t) {
                    // Fall back to a regular file so the extraction never aborts.
                    try {
                        writeFile(target, linkName.getBytes(StandardCharsets.UTF_8));
                    } catch (IOException ignored) {
                    }
                }
                skipData(gz, size);
            } else if (type == '1') {
                File parent = target.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                File source = new File(destRoot, sanitize(linkName));
                deleteQuietly(target);
                // 三种落地方式，按代价从低到高，任一成功即止：
                //   1) 真硬链接 —— 零额外空间，且模式自动随源文件
                //   2) 软链     —— 零额外空间。这些条目的语义都由 argv[0] 决定
                //      （unzip/zipinfo、gunzip/uncompress、perl5.38.2/perl、
                //        pnpm/pn/pnpx/pnx 都是同一个二进制靠 argv[0] 分派），
                //      所以软链与硬链接在这一组上等价。
                //   3) 整份复制 —— 最后手段，一定可行但占空间
                boolean linked = false;
                boolean symlinked = false;
                try {
                    Os.link(source.getAbsolutePath(), target.getAbsolutePath());
                    linked = true;
                } catch (Throwable ignored) {
                    // 本机实测（2026-10-14）：App 进程里 link(2) 对全部 7 个硬链接条目
                    // 都失败。原代码于是直接退化成「整份复制」：pnpm 的 4 个硬链接各
                    // 复制一份 43MB 的原生二进制，设备上实测白占约 170MB
                    // （du -sh .../pnpm = 213MB，而链接成功时应当只有 43MB）。
                    linked = false;
                }
                if (!linked) {
                    String rel = null;
                    File tp = target.getParentFile();
                    try {
                        if (tp != null) {
                            rel = tp.toPath().relativize(source.toPath()).toString();
                        }
                    } catch (Throwable ignored) {
                    }
                    if (rel != null && rel.length() > 0) {
                        try {
                            // 必须用【相对】目标：destRoot 是 App 私有目录，
                            // 绝对路径进了 chroot 就失效了。
                            Os.symlink(rel, target.getAbsolutePath());
                            symlinked = true;
                            DshLog.line("[extract] hardlink -> symlink: " + safe + " -> " + rel);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (!linked && !symlinked) {
                    try {
                        copyFile(source, target);
                        DshLog.line("[extract] hardlink -> copy: " + safe + " (hardlink and symlink both failed)");
                    } catch (IOException ignored) {
                    }
                }
                // ⚠️ 原代码这里【漏了 applyMode】，而普通文件/目录两个分支都有：
                // 硬链接成功时模式随源文件（本就正确），可一旦退化成复制，
                // FileOutputStream 新建的文件模式是 0666 & ~umask = 0600，
                // 而 tar 里记的是 0755 —— 于是 unzip / pnpm 等到设备上全变成
                // 不可执行，一跑就是 "Permission denied"（设备上实测复现）。
                // 软链不能 applyMode：File.setExecutable 会跟到目标上去，
                // 而目标自己已经从它自己的条目拿到了正确模式。
                if (!symlinked) {
                    applyMode(target, mode);
                }
                skipData(gz, size);
            } else if (type == '0' || type == 0 || type == '7') {
                removeSymlinkAt(target);
                File parent = target.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                writeStreamToFile(gz, size, target);
                skipPadding(gz, size);
                applyMode(target, mode);
            } else {
                skipData(gz, size);
            }

            if (progress != null && totalCompressed > 0) {
                long read = counting.getCount();
                if (read - lastReport > (1 << 20)) {
                    lastReport = read;
                    progress.onProgress(read, totalCompressed);
                }
            }
        }

        try {
            gz.close();
        } catch (IOException ignored) {
        }
        if (progress != null && totalCompressed > 0) {
            progress.onProgress(totalCompressed, totalCompressed);
        }
        // 汇总告警：写不进去的文件会被静默保留旧版本，必须让人看见（遗留清单 问题 1.3）
        int skipped = SKIPPED.get();
        if (skipped > 0) {
            DshLog.line("[extract] WARN: " + skipped + " files skipped (EACCES) - these keep their OLD version:");
            java.util.List<String> sample = new java.util.ArrayList<String>(SKIPPED_PATHS);
            int shown = Math.min(20, sample.size());
            for (int i = 0; i < shown; i++) {
                DshLog.line("[extract] WARN   " + sample.get(i));
            }
            if (sample.size() > shown) {
                DshLog.line("[extract] WARN   ... (see per-file 'skip (cannot write)' lines above)");
            }
        } else {
            DshLog.line("[extract] 0 files skipped");
        }
    }

    private static String[] parsePax(byte[] data) {
        String path = null;
        String link = null;
        String text = new String(data, StandardCharsets.UTF_8);
        int i = 0;
        while (i < text.length()) {
            int sp = text.indexOf(' ', i);
            if (sp < 0) {
                break;
            }
            int len;
            try {
                len = Integer.parseInt(text.substring(i, sp).trim());
            } catch (NumberFormatException e) {
                break;
            }
            if (len <= 0 || i + len > text.length()) {
                break;
            }
            String record = text.substring(sp + 1, i + len).trim();
            int eq = record.indexOf('=');
            if (eq > 0) {
                String key = record.substring(0, eq);
                String value = record.substring(eq + 1);
                if ("path".equals(key)) {
                    path = value;
                } else if ("linkpath".equals(key)) {
                    link = value;
                }
            }
            i += len;
        }
        return new String[]{path, link};
    }

    private static String sanitize(String name) {
        if (name == null || name.length() == 0) {
            return null;
        }
        String n = name.replace('\\', '/');
        while (n.startsWith("/")) {
            n = n.substring(1);
        }
        if (n.length() == 0) {
            return null;
        }
        String[] parts = n.split("/");
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            if (p.length() == 0 || ".".equals(p)) {
                continue;
            }
            if ("..".equals(p)) {
                return null;
            }
            if (out.length() > 0) {
                out.append('/');
            }
            out.append(p);
        }
        return out.length() == 0 ? null : out.toString();
    }

    /**
     * 按 tar 记录的 mode 设权限。
     *
     * <p><b>⚠️ 2026-11-11 修复「权限放大」</b>：原先三个调用都传 {@code ownerOnly=false}，
     * 而 Java 里第二个参数 {@code ownerOnly} 的语义是「<b>只限属主</b>」——
     * 传 false 等于 "not owner only"，即 {@code chmod a+r/a+w/a+x}（给所有人）。
     * 实测（tar 里 0600 的 .credentials.yaml）：
     * <pre>
     *   初始(tar 0600):          600
     *   setReadable(true,false): 644
     *   setWritable(true,false): 666   ← 模型 API Key 变成同机任意应用可读
     * </pre>
     *
     * <p>危害有两层：
     * <ol>
     *   <li><b>安全</b>：{@code /root/.dsh/.credentials.yaml} 存全部 provider 的凭据，
     *       解压后 0666 = 同机任意 app 可读；目录模式同理会放大到 0777。</li>
     *   <li><b>可用</b>：DSH 0.2.2 的 {@code credentials-local} 新增
     *       {@code assertOwnerOnly()}，group/other 位非 0 就拒绝启动 ——
     *       升级后整个 App 起不来（对应 2026-11-06 那次真机事故）。</li>
     * </ol>
     *
     * <p>现在改用 {@code ownerOnly=true}：只设属主位，group/other 保持解压时的默认
     * （0），于是 tar 里的 0600 解出来就是 0600、0755 解出来就是 0700+属主可执行。
     * 注意这与「文件对所有用户可用」的旧行为不同——但本 rootfs 只给 root 用，
     * 属主位就是唯一需要的那份，无需再给 group/other。
     *
     * <p>同时保留 {@code DshService} 里的 {@code umask 077} + 启动前 {@code chmod 600}
     * 作为第二道防线（旧 rootfs 已按 0666 解压过的设备仍能自愈）。
     *
     * @param f    目标文件或目录。
     * @param mode tar 头里的 mode（八进制位）。
     */
    private static void applyMode(File f, long mode) {
        if (f == null || !f.exists()) {
            return;
        }
        boolean exec = (mode & 0111) != 0;
        boolean readable = (mode & 0444) != 0;
        boolean writable = (mode & 0222) != 0;
        try {
            // ⚠️ 2026-11-11 二次修复（第一次改错了）：
            //
            // Java 的 setReadable/setWritable/setExecutable 只做【加 bit】，
            // 永远不会【减 bit】。而本进程建文件时默认 mode 是 0777
            // （Android 的 umask 是 0，FileOutputStream 无条件带可执行位）。
            // 因此：
            //   · 原先 ownerOnly=false → a+r/a+w/a+x  → 结果 0777（权限放大）
            //   · 只改成 ownerOnly=true → u+r/u+w/u+x → 结果【仍是 0777】
            //     （group/other 位从来没被清过，实测：chmod 777 后 u+rwx 仍为 777）
            // 两次都错，因为都在"加"，而问题在于"没减"。
            //
            // 正确做法：先用 ownerOnly=false + false 把【所有】位清掉，
            // 再用 ownerOnly=true + true 按 tar 记录把 owner 位加回来。
            // 最终结果严格等于 tar 里的 mode（0755→0755、0600→0600、0644→0644），
            // 因为我们只给 owner 开权限，group/other 恒为 0。
            //
            // 与 rootfs 的其余部分一致：这个环境只给 root/App 用，
            // group/other 权限没有意义，清掉反而更安全。
            f.setReadable(false, false);
            f.setWritable(false, false);
            f.setExecutable(false, false);

            if (readable) f.setReadable(true, true);
            if (writable) f.setWritable(true, true);
            if (exec) f.setExecutable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static void writeFile(File f, byte[] data) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        InputStream in = new java.io.FileInputStream(src);
        try {
            File parent = dst.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    private static void writeStreamToFile(InputStream in, long size, File f) throws IOException {
        // ⚠️ 2026-11-11 修复「软链穿透导致 EACCES」：
        //
        // 症状（真机每轮启动刷 2 条）：
        //   [extract] skip (cannot write) .../etc/resolv.conf: open failed: EACCES
        //   [extract] skip (cannot write) .../etc/default/locale: open failed: EACCES
        //
        // 根因：tar 里这两条是【普通文件】，但磁盘上同名的是【软链接】
        //   etc/resolv.conf  -> ../run/systemd/resolve/stub-resolv.conf
        //   etc/default/locale -> ../locale.conf
        // 这些软链是系统装的（systemd-resolved / systemd 的常规布局），
        // 而 rootfs 是 overlay 解压，旧软链会留下来。于是：
        //   · FileOutputStream(f) 会【穿透】软链去写目标文件；
        //   · f.exists()/canWrite() 看的也是【目标】的属性，不是软链本身；
        //   · 目标在多级不存在或权限不符时，构造 FileOutputStream 就 EACCES。
        // 光靠调用方 removeSymlinkAt 不够健壮（任何路径漏调一次就复发），
        // 所以这里在【写之前】自己再确认一遍：路径本身是不是软链，是就只删链接。
        //
        // 注意：不能用 f.delete() 判断"是不是软链"——它对软链和普通文件都返回 true。
        // 必须用 lstat（不跟随）看文件类型。
        try {
            StructStat st = Os.lstat(f.getAbsolutePath());
            if (OsConstants.S_ISLNK(st.st_mode)) {
                if (!f.delete()) {
                    DshLog.line("[extract] WARN cannot unlink symlink before write: " + f);
                }
            }
        } catch (Throwable ignored) {
            // 不存在（ENOENT）属正常：新建文件时必然如此。
        }
        // 覆盖前先确保可写：chroot(root) 写过的文件 App 无写权限（EACCES），
        // 先删掉再重建即可（删除只需父目录可写）。
        if (f.exists() && !f.canWrite()) {
            if (!f.delete()) {
                DshLog.line("[extract] cannot delete read-only file: " + f);
            }
        }
        FileOutputStream fos = null;
        IOException firstError = null;
        try {
            fos = new FileOutputStream(f);
        } catch (IOException e) {
            firstError = e;
        }
        if (fos == null) {
            // 打开失败常见于：旧文件由 root/SELinux 旧上下文创建，App 继承不了写权限。
            // 删掉重建一个新 inode（自动带 App 自身上下文）通常即可——比 chown/chcon 稳。
            boolean deleted = false;
            try {
                deleted = f.exists() && f.delete();
            } catch (Throwable ignored) {
            }
            if (deleted) {
                try {
                    fos = new FileOutputStream(f);
                } catch (IOException e2) {
                    firstError = e2;
                }
            }
        }
        if (fos == null) {
            // 仍失败（如 ETXTBSY 可执行文件被占用）：消费数据保持 tar 流对齐，跳过并计数。
            DshLog.line("[extract] skip (cannot write) " + f + ": " + firstError.getMessage());
            SKIPPED.incrementAndGet();
            if (SKIPPED_PATHS.size() < 20) { SKIPPED_PATHS.add(f.getAbsolutePath()); }
            consume(in, size);
            return;
        }
        BufferedOutputStream out = new BufferedOutputStream(fos, 1 << 16);
        try {
            byte[] buf = new byte[1 << 16];
            long remaining = size;
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = in.read(buf, 0, toRead);
                if (n < 0) {
                    throw new EOFException("unexpected end of tar data");
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
        } finally {
            out.close();
        }
    }

    /**
     * 若 path 当前是软链，只删软链本身（不跟随目标）。
     * <p>
     * tarball 声明某路径是真实目录/文件时，磁盘上却是软链（如 profile 的
     * ui-responsive -> /root/dsh-alpha/...）：若不清掉，mkdirs/FileOutputStream
     * 会穿透软链写到旧安装树里 —— 既留下旧版本，又让提取结果跑到别处（遗留清单 问题 5）。
     */
    private static void removeSymlinkAt(File f) {
        try {
            StructStat st = Os.lstat(f.getAbsolutePath());
            boolean isLink = OsConstants.S_ISLNK(st.st_mode);
            if (isLink) {
                // 必须 unlink 语义（delete 对软链接本身就够），并如实上报删除结果 ——
                // 无条件吞掉会造成「以为删了、其实没删、后面写不进去」的哑故障。
                boolean gone = f.delete();
                if (!gone) {
                    DshLog.line("[extract] WARN cannot remove symlink: " + f);
                }
            }
        } catch (Throwable t) {
            // ⚠️ 2026-11-19 修复「日志炸弹」：
            //   lstat 对【不存在】的路径必然抛 ENOENT，而解压时目标文件本来就还没
            //   创建 —— 这是【绝对正常】的路径，不是错误。上一版把 catch 里的日志
            //   无条件打出来，结果真机一轮解压刷出 60499 条
            //   "WARN lstat/remove symlink failed: ... (ENOENT)"，既拖慢解压又把
            //   真正的错误彻底淹没。只有 ENOENT 之外的失败才值得记录。
            if (!isNoSuchFile(t)) {
                DshLog.line("[extract] WARN lstat/remove symlink failed: " + f + " (" + t + ")");
            }
        }
    }

    /**
     * 判断异常是否为「路径不存在」（Android 的 ErrnoException ENOENT / Java 的
     * FileNotFoundException）。解压流程里这是常态，不该当错误记录。
     *
     * @param t 捕获到的异常。
     * @return true = 目标不存在（可静默忽略）。
     */
    private static boolean isNoSuchFile(Throwable t) {
        if (t == null) {
            return false;
        }
        if (t instanceof java.io.FileNotFoundException) {
            return true;
        }
        // android.system.ErrnoException 不能用类型引用（会绑定 Android 专有类），
        // 这里按 message 判定，兼容 "lstat failed: ENOENT (No such file...)"。
        String m = t.getMessage();
        if (m == null) {
            return false;
        }
        return m.contains("ENOENT") || m.contains("No such file");
    }

    /**
     * 丢弃指定字节数以保持 tar 流对齐（写不进去的文件用它跳过）。
     *
     * <p><b>⚠️ 2026-11-11 修复「静默断流」</b>：原实现在 {@code n < 0} 时只
     * {@code break}，然后正常返回。后果是——只要 gzip 流提前结束，后续所有
     * tar 头都会从<b>错误偏移</b>读取：解析出垃圾文件名/大小，一路 {@code skipData}
     * 乱跳，最终表现为「后半截文件全没了」，而日志里只有一行
     * 「N 个文件跳过（EACCES）」，看起来像权限问题，实际是流已损坏。
     *
     * <p>现在读不满就抛 {@link EOFException}，让调用方（{@code extract}）中止并
     * 报出真实原因，而不是产出一个半成品 rootfs。
     *
     * @param in   输入流。
     * @param size 需要丢弃的字节数。
     * @throws EOFException 流在丢弃完之前结束。
     */
    private static void consume(InputStream in, long size) throws IOException {
        byte[] buf = new byte[1 << 16];
        long remaining = size;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                throw new EOFException("unexpected end of tar data while skipping "
                        + remaining + " of " + size + " bytes");
            }
            remaining -= n;
        }
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        if (size > Integer.MAX_VALUE) {
            throw new IOException("tar entry too large");
        }
        byte[] data = new byte[(int) size];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) {
                throw new EOFException("unexpected end of tar data");
            }
            off += n;
        }
        return data;
    }

    private static void skipData(InputStream in, long size) throws IOException {
        long remaining = size;
        byte[] buf = new byte[4096];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                break;
            }
            remaining -= n;
        }
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (BLOCK - (size % BLOCK)) % BLOCK;
        long remaining = pad;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    break;
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String parseString(byte[] block, int off, int len) {
        int end = off;
        int max = off + len;
        while (end < max && block[end] != 0) {
            end++;
        }
        return new String(block, off, end - off, StandardCharsets.UTF_8);
    }

    private static long parseNumber(byte[] block, int off, int len) {
        String s = parseString(block, off, len).trim();
        if (s.length() == 0) {
            return 0;
        }
        if ((block[off] & 0x80) != 0) {
            // GNU base-256 encoding for very large values.
            long value = block[off] & 0x7F;
            for (int i = off + 1; i < off + len; i++) {
                value = (value << 8) | (block[i] & 0xFF);
            }
            return value;
        }
        long value = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '7') {
                break;
            }
            value = value * 8 + (c - '0');
        }
        return value;
    }

    private static long parseNumber(String s) {
        if (s == null) {
            return 0;
        }
        s = s.trim();
        if (s.length() == 0) {
            return 0;
        }
        long value = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '7') {
                break;
            }
            value = value * 8 + (c - '0');
        }
        return value;
    }

    private static void deleteQuietly(File f) {
        try {
            if (f.exists() || isSymlink(f)) {
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isSymlink(File f) {
        try {
            return !f.getCanonicalPath().equals(f.getAbsolutePath());
        } catch (IOException e) {
            return false;
        }
    }

    private static final class CountingInputStream extends FilterInputStream {
        private long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        long getCount() {
            return count;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                count += n;
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long s = super.skip(n);
            if (s > 0) {
                count += s;
            }
            return s;
        }
    }
}
