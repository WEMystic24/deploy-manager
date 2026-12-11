package com.example.deploy.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.LinkedHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.example.deploy.config.DeployProperties;
import com.example.deploy.model.AppStatus;
import com.example.deploy.model.CommandResult;
import com.example.deploy.model.DeployResult;
import com.example.deploy.model.DeployTarget;
import com.example.deploy.model.DeployTask;
import com.example.deploy.model.DynamicCodeRequiredException;
import com.example.deploy.model.ServerConfig;
import com.example.deploy.model.StepStatus;
import com.example.deploy.ssh.SshService;
import com.example.deploy.ssh.SshSession;
import com.example.deploy.store.DeployTargetStore;
import com.example.deploy.store.ServerConfigStore;
import com.example.deploy.util.ShellUtil;
import com.jcraft.jsch.SftpProgressMonitor;

/**
 * 发布 / 启停 / 状态查询的核心逻辑。
 *
 * <p>操作维度是「发布配置」（DeployTarget）：一个服务器可挂多个发布配置，
 * 各自拥有独立的发布目录、jar 名称与启动参数。接口入参均为 targetId。</p>
 *
 * <p>发布、启动、停止、重启、回滚均改为<b>异步执行</b>：方法立即返回一个 {@link DeployTask}（含 taskId
 * 与预声明的步骤列表），真正的操作在后台线程中进行，每进入 / 完成一个步骤都会把进度推送给前端，
 * 上传阶段还会实时上报字节进度。前端用 taskId 通过 SSE 订阅实时进度。</p>
 */
@Service
public class DeployService {

    private static final Logger log = LoggerFactory.getLogger(DeployService.class);

    private final DeployProperties properties;
    private final ServerConfigStore store;
    private final DeployTargetStore targetStore;
    private final SshService sshService;
    private final OperationLogService operationLogService;
    private final DynamicCodeStore dynamicCodeStore;

    /** 后台执行线程池 */
    private final ExecutorService executor = Executors.newCachedThreadPool();
    /** taskId -> 任务 */
    private final ConcurrentHashMap<String, DeployTask> taskMap = new ConcurrentHashMap<String, DeployTask>();
    /** targetId -> 最近一次任务 id（供前端重连 / 查看） */
    private final ConcurrentHashMap<String, String> lastTaskByTarget = new ConcurrentHashMap<String, String>();

    public DeployService(DeployProperties properties, ServerConfigStore store, DeployTargetStore targetStore,
                         SshService sshService, OperationLogService operationLogService,
                         DynamicCodeStore dynamicCodeStore) {
        this.properties = properties;
        this.store = store;
        this.targetStore = targetStore;
        this.sshService = sshService;
        this.operationLogService = operationLogService;
        this.dynamicCodeStore = dynamicCodeStore;
    }

    // ---------------------------------------------------------------- 任务查询

    public DeployTask getTask(String taskId) {
        return taskMap.get(taskId);
    }

    public String lastTaskId(String targetId) {
        return lastTaskByTarget.get(targetId);
    }

    // ---------------------------------------------------------------- 发布入口

    /** 页面上传 jar 后发布（异步，返回任务） */
    public DeployTask deployByUploadAsync(String targetId, MultipartFile file, boolean restart) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的 jar 包");
        }
        String originalName = file.getOriginalFilename() == null ? "app.jar" : file.getOriginalFilename();
        if (!originalName.toLowerCase().endsWith(".jar")) {
            throw new IllegalArgumentException("只允许上传 .jar 文件");
        }
        ServerConfig config = resolveConfig(targetId);
        DeployTarget target = resolveTarget(targetId);
        File local = target.isCustomDeploy()
                ? saveUploadFileKeepName(config, target, file, originalName)
                : saveUploadFile(config, target, file, originalName);
        DeployTask task = createTask(config, target, "DEPLOY");
        declareBackendSteps(task, target, restart);
        final ServerConfig cfg = config;
        LinkedHashMap<String, File> jars = new LinkedHashMap<String, File>();
        jars.put(remoteJarName(target, local, originalName), local);
        executor.submit(() -> doDeploy(task, cfg, target, jars, restart, "上传文件 " + originalName));
        return task;
    }

    /**
     * 一次上传多个 jar 包并统一发布（自定义部署专用）：所有 jar 先落到本服务，
     * 再在一个任务内依次传输到目标服务器（保持原文件名），最后只停止 / 启动一次。
     */
    public DeployTask deployByUploadsAsync(String targetId, List<MultipartFile> files, boolean restart) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的 jar 包");
        }
        DeployTarget probe = resolveTarget(targetId);
        if (files.size() > 1 && !probe.isCustomDeploy()) {
            throw new IllegalArgumentException("默认部署只支持单个 jar 包，如需一次更新多个 jar 请切换为「自定义部署」");
        }
        for (MultipartFile f : files) {
            if (f == null || f.isEmpty()) {
                throw new IllegalArgumentException("存在空的 jar 文件，请重新选择");
            }
            String n = f.getOriginalFilename() == null ? "" : f.getOriginalFilename();
            if (!n.toLowerCase().endsWith(".jar")) {
                throw new IllegalArgumentException("只允许上传 .jar 文件：" + n);
            }
        }
        ServerConfig config = resolveConfig(targetId);
        DeployTarget target = resolveTarget(targetId);
        LinkedHashMap<String, File> jars = new LinkedHashMap<String, File>();
        for (MultipartFile f : files) {
            String name = f.getOriginalFilename();
            File local = target.isCustomDeploy()
                    ? saveUploadFileKeepName(config, target, f, name)
                    : saveUploadFile(config, target, f, name);
            jars.put(remoteJarName(target, local, name), local);
        }
        DeployTask task = createTask(config, target, "DEPLOY");
        declareBackendSteps(task, target, restart);
        final ServerConfig cfg = config;
        final String desc = jars.size() == 1
                ? "上传文件 " + jars.keySet().iterator().next()
                : "上传 " + jars.size() + " 个 jar 包";
        executor.submit(() -> doDeploy(task, cfg, target, jars, restart, desc));
        return task;
    }

    /**
     * 上传到目标服务器时使用的 jar 文件名：自定义部署保持原文件名（自定义启动命令按名引用），
     * 默认部署统一重命名为配置里的 jarName。
     */
    private static String remoteJarName(DeployTarget target, File local, String originalName) {
        if (target.isCustomDeploy()) {
            String n = originalName == null ? "" : new File(originalName).getName().trim();
            // 分片上传合并产物命名为 final-<原文件名>，这里还原原始文件名
            if (n.startsWith("final-")) {
                n = n.substring("final-".length());
            }
            return n.isEmpty() ? local.getName() : n;
        }
        return target.getJarName();
    }


    /** 直接使用本机已有的 jar 发布（例如 Maven 打好的 target/xxx.jar），异步返回任务 */
    public DeployTask deployByLocalPathAsync(String targetId, String localPath, boolean restart) {
        if (ShellUtil.isBlank(localPath)) {
            throw new IllegalArgumentException("请填写本机 jar 包路径");
        }
        File local = new File(localPath.trim());
        if (!local.exists() || !local.isFile()) {
            throw new IllegalArgumentException("本机 jar 包不存在: " + local.getAbsolutePath());
        }
        if (!local.getName().toLowerCase().endsWith(".jar")) {
            throw new IllegalArgumentException("只支持 .jar 文件");
        }
        ServerConfig config = resolveConfig(targetId);
        DeployTarget target = resolveTarget(targetId);
        DeployTask task = createTask(config, target, "DEPLOY");
        declareBackendSteps(task, target, restart);
        final ServerConfig cfg = config;
        LinkedHashMap<String, File> jars = new LinkedHashMap<String, File>();
        jars.put(remoteJarName(target, local, local.getName()), local);
        executor.submit(() -> doDeploy(task, cfg, target, jars, restart, "本机路径 " + local.getAbsolutePath()));
        return task;
    }

    /**
     * 上传 conf 文件（yml / properties 等）到发布配置的 conf 目录：同名覆盖，不影响运行中的进程。
     * 目录不存在会自动创建；先 SFTP 到中转目录再 cp，兼容开启了 su 的 root 目录。
     *
     * @return {confDir: 实际目录, files: 已上传文件名列表}
     */
    public Map<String, Object> uploadConfFiles(String targetId, List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的 conf 文件");
        }
        DeployTarget target = targetStore.get(targetId);
        if (target == null) {
            throw new IllegalArgumentException("发布配置不存在");
        }
        if ("frontend".equals(target.getType())) {
            throw new IllegalArgumentException("前端配置不支持上传 conf 文件");
        }
        if (ShellUtil.isBlank(target.getRemoteDir())) {
            throw new IllegalArgumentException("发布配置「" + target.getName()
                    + "」尚未填写 jar 包目录，请先编辑发布配置");
        }
        ServerConfig config = store.getForConnect(target.getServerId());
        String confDir = target.effectiveConfDir();
        List<String> saved = new ArrayList<String>();
        long t0 = System.currentTimeMillis();
        SshSession session = null;
        try {
            session = sshService.open(config);
            CommandResult mk = exec(session, config, "mkdir -p " + ShellUtil.quote(confDir));
            if (!mk.isSuccess()) {
                throw new IllegalStateException("创建 conf 目录失败：" + mk.getOutput());
            }
            for (MultipartFile f : files) {
                if (f == null || f.isEmpty()) {
                    continue;
                }
                String raw = f.getOriginalFilename();
                String name = raw == null ? "" : new File(raw).getName().trim();
                if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                    throw new IllegalArgumentException("非法的 conf 文件名：" + raw);
                }
                File local = saveUploadFile(config, target, f, name);
                try {
                    // 只取文件名落到 conf 目录，不保留浏览器带来的子目录结构
                    session.uploadViaStaging(local, confDir + "/" + name, null);
                } finally {
                    // 本服务只是中转，上传完成后删除本地临时文件
                    if (local.exists() && !local.delete()) {
                        log.warn("[conf] 本地临时文件清理失败: {}", local.getAbsolutePath());
                    }
                }
                saved.add(name);
                log.info("[conf] 已上传 {} → {}/{}", name, confDir, name);
            }
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("confDir", confDir);
            result.put("files", saved);
            operationLogService.record(config, "CONF_UPLOAD", true,
                    System.currentTimeMillis() - t0,
                    "上传 conf 文件 " + saved.size() + " 个 → " + confDir + "：" + String.join("、", saved));
            return result;
        } catch (RuntimeException e) {
            operationLogService.record(config, "CONF_UPLOAD", false,
                    System.currentTimeMillis() - t0, "上传 conf 文件失败：" + e.getMessage());
            throw e;
        } finally {
            closeQuietly(session);
        }
    }

    /**
     * 前端静态资源发布：读取本机发布路径（目录或单文件），
     * 按配置决定是否先打成 zip，再 SFTP 到远程发布目录，最后执行「发布后执行命令」。
     */
    public DeployTask deployFrontendAsync(String targetId) {
        DeployTarget target = resolveTarget(targetId);
        if (!"frontend".equals(target.getType())) {
            throw new IllegalArgumentException("该发布配置不是前端类型，请使用后端发布流程");
        }
        if (ShellUtil.isBlank(target.getFrontendPath())) {
            throw new IllegalArgumentException("该前端配置没有填写「本机发布路径」，无法从本机目录发布；"
                    + "请改用「手动上传压缩包 → 上传并解压」，或先编辑配置填写本机发布路径");
        }
        File src = new File(target.getFrontendPath().trim());
        if (!src.exists()) {
            throw new IllegalArgumentException("本机发布路径不存在: " + src.getAbsolutePath());
        }
        ServerConfig config = resolveConfig(targetId);
        DeployTask task = createTask(config, target, "DEPLOY");
        declareFrontendSteps(task, target, isArchive(src));
        final ServerConfig cfg = config;
        final String folder = frontendFolder(target, src.getName());
        executor.submit(() -> doFrontendDeploy(task, cfg, target, src, folder));
        return task;
    }

    /** 按配置类型分流的文件发布入口：前端类型走静态资源发布，后端类型走 jar 发布（含重启）。用于「选择文件上传」发布 */
    public DeployTask deployFileAsync(String targetId, String localPath, boolean restart) {
        return deployFileAsync(targetId, localPath, restart, null);
    }

    /**
     * @param folderOverride 前端类型可选：用户选定的部署子目录（null = 按配置 / 文件名推导）
     */
    public DeployTask deployFileAsync(String targetId, String localPath, boolean restart, String folderOverride) {
        DeployTarget target = resolveTarget(targetId);
        if ("frontend".equals(target.getType())) {
            return deployFrontendFileAsync(targetId, localPath, folderOverride);
        }
        return deployByLocalPathAsync(targetId, localPath, restart);
    }

    /**
     * 前端类型：手动上传一个压缩包（zip / 7z）并自动解压到发布目录。
     * <p>走完整的前端发布流程（连接 → 准备目录 → 备份 →（清空）→ 上传压缩包 → 解压），
     * 只是文件来源是浏览器上传的压缩包，而不是「本机发布路径」。压缩包在服务器上命名为
     * {@code <部署子目录名>.zip|.7z}，解压后自动删除，不依赖「发布后执行命令」。
     * <p>格式按文件内容识别：Windows 文件对话框在只允许 .zip 时会把手选的 dist.7z 自动改名成
     * dist.7z.zip，扩展名不可信。
     */
    public DeployTask deployFrontendZipAsync(String targetId, MultipartFile file) {
        return deployFrontendZipAsync(targetId, file, null);
    }

    /**
     * @param folderOverride 用户在「部署子目录与压缩包名不一致」弹窗里选定的目录（null = 按配置 / 文件名推导）
     */
    public DeployTask deployFrontendZipAsync(String targetId, MultipartFile file, String folderOverride) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的压缩包");
        }
        String original = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        DeployTarget target = resolveTarget(targetId);
        if (!"frontend".equals(target.getType())) {
            throw new IllegalArgumentException("该发布配置不是前端类型，请使用后端的 jar 上传");
        }
        ServerConfig config = resolveConfig(targetId);
        File local = saveUploadFile(config, target, file, original);
        ArchiveFormat fmt = detectArchive(local);
        if (fmt == ArchiveFormat.NONE) {
            local.delete();
            throw new IllegalArgumentException("不是有效的 zip / 7z 压缩包：" + original
                    + "（请用 zip -r 或 7z a 重新打包，不要只改扩展名）");
        }
        // 部署子目录优先级：本机发布路径 → 弹窗选定 → 压缩包内唯一顶层文件夹 → 配置 → 包名
        // 多台服务器的包名常常不一样（dist(有统一身份认证).zip / dist(1).zip），但包里都是 dist 文件夹，
        // 所以优先按「包内的文件夹」定目录，包名只在包里没有唯一顶层目录时才用
        String archiveTop = fmt == ArchiveFormat.ZIP ? zipTopLevelDir(local) : null;
        String folder = frontendFolder(target, original, folderOverride, archiveTop);
        DeployTask task = createTask(config, target, "DEPLOY");
        declareFrontendSteps(task, target, true);
        final ServerConfig cfg = config;
        // 用户明确选了目录、或按包内文件夹确定了目录时强制写回配置（原来只在配置为空时才记，
        // 导致换了包名 / 换了包内目录也一直用旧目录）
        final DeployTarget t = rememberFrontendFolder(target, folder,
                folderNeedsPersist(target, folder, folderOverride));
        executor.submit(() -> doFrontendDeploy(task, cfg, t, local, folder));
        return task;
    }

    /** 前端类型：用本服务磁盘上已有的文件（如分片上传合并产物 / 本机打包产物）发布静态资源，异步返回任务 */
    public DeployTask deployFrontendFileAsync(String targetId, String localPath) {
        return deployFrontendFileAsync(targetId, localPath, null);
    }

    public DeployTask deployFrontendFileAsync(String targetId, String localPath, String folderOverride) {
        DeployTarget target = resolveTarget(targetId);
        if (!"frontend".equals(target.getType())) {
            throw new IllegalArgumentException("该发布配置不是前端类型，请使用后端发布流程");
        }
        if (ShellUtil.isBlank(localPath)) {
            throw new IllegalArgumentException("发布文件路径不能为空");
        }
        File src = new File(localPath.trim());
        if (!src.exists() || !src.isFile()) {
            throw new IllegalArgumentException("发布文件不存在: " + localPath);
        }
        ServerConfig config = resolveConfig(targetId);
        DeployTask task = createTask(config, target, "DEPLOY");
        declareFrontendSteps(task, target, isArchive(src));
        final ServerConfig cfg = config;
        // 与 upload-zip 一致：zip 包内有唯一顶层文件夹时，以包内文件夹为部署子目录
        String archiveTop = detectArchive(src) == ArchiveFormat.ZIP ? zipTopLevelDir(src) : null;
        final String folder = frontendFolder(target, src.getName(), folderOverride, archiveTop);
        final DeployTarget t = rememberFrontendFolder(target, folder,
                folderNeedsPersist(target, folder, folderOverride));
        executor.submit(() -> doFrontendDeploy(task, cfg, t, src, folder));
        return task;
    }

    /**
     * 前端部署子目录名，按优先级：
     * <ol>
     *   <li>「本机发布路径」末级目录名（站点目录固定，不因上传别的包而改变）；</li>
     *   <li>{@code folderOverride}：用户在弹窗里明确选择的目录；</li>
     *   <li>配置里的部署子目录 —— <b>站点目录是配置，不随包内目录变化</b>；
     *       历史遗留的「dist(说明) (1)」这类装饰名会收敛成主体名（dist）；</li>
     *   <li>{@code archiveTop}：配置里还没有目录时，用压缩包内的唯一顶层文件夹；</li>
     *   <li>本次上传的文件名（dist.zip → dist）；</li>
     *   <li>兜底 app。</li>
     * </ol>
     */
    private static String frontendFolder(DeployTarget target, String fileName) {
        return frontendFolder(target, fileName, null, null);
    }

    private static String frontendFolder(DeployTarget target, String fileName, String folderOverride) {
        return frontendFolder(target, fileName, folderOverride, null);
    }

    private static String frontendFolder(DeployTarget target, String fileName, String folderOverride,
                                         String archiveTop) {
        // 本机发布路径是权威目录（nginx 指向它），显式覆盖只在没有本机路径时生效
        if (target != null && ShellUtil.isNotBlank(target.getFrontendPath())) {
            String fn = target.deployFolderName();
            if (ShellUtil.isNotBlank(fn)) {
                // 兼容旧版本误记的值：上传 dist.7z.zip 时曾把子目录记成 dist.7z，这里纠正成 dist
                String cleaned = stripArchiveSuffix(fn.trim());
                return cleaned.isEmpty() ? fn.trim() : cleaned;
            }
        }
        if (ShellUtil.isNotBlank(folderOverride)) {
            return checkedFolderName(folderOverride);
        }
        String current = target == null ? null : target.deployFolderName();
        if (ShellUtil.isNotBlank(current)) {
            // 配置里的目录优先：包内是 dist/ 还是 dist(1)/，都发到同一个站点目录；
            // 带「(说明)/(1)/- 副本」装饰的历史值收敛成主体名，避免每换一个包就多一个目录
            String root = folderRoot(current.trim());
            if (!root.isEmpty() && !root.equalsIgnoreCase(current.trim()) && isSafeFolderName(root)) {
                return root;
            }
            String cleaned = stripArchiveSuffix(current.trim());
            return cleaned.isEmpty() ? current.trim() : cleaned;
        }
        // 配置里还没有目录（首次上传）：按包内唯一顶层文件夹 → 包名 推导，
        // 同样收敛装饰名（包内是 dist(说明) (1)/ 也要落到 dist）
        if (ShellUtil.isNotBlank(archiveTop) && isSafeFolderName(archiveTop)) {
            String root = folderRoot(archiveTop);
            return (root.isEmpty() || !isSafeFolderName(root)) ? archiveTop.trim() : root;
        }
        if (ShellUtil.isNotBlank(fileName)) {
            // 去掉上传落盘时加的前缀（分片合并产物 final-xxx.zip、时间戳 xxx-xxx.zip）
            String base = new File(fileName).getName()
                    .replaceAll("^final-", "")
                    .replaceAll("^\\d{14,17}-", "");
            // 去掉压缩包后缀：dist.7z.zip（Windows 文件对话框自动补 .zip）要连 .7z 一起去掉，
            // 否则部署子目录会变成 dist.7z，远端包名再拼后缀就成了 dist.7z.zip
            base = stripArchiveSuffix(base);
            // 先收敛装饰名（dist(说明) (1) → dist），再做非法字符替换，避免留下多余的下划线
            String root = folderRoot(base);
            if (!root.isEmpty() && !root.contains("..")) {
                base = root;
            }
            base = base.replaceAll("[\\\\/:*?\"<>|\\s]", "_").trim();
            if (!base.isEmpty() && !base.contains("..")) {
                return base;
            }
        }
        return "app";
    }

    /** 反复去掉末尾的压缩包后缀：dist.7z.zip → dist.7z → dist */
    private static String stripArchiveSuffix(String name) {
        String s = name == null ? "" : name;
        String prev;
        do {
            prev = s;
            s = s.replaceAll("(?i)\\.(zip|7z|tar\\.gz|tgz|tar)$", "");
        } while (!s.equals(prev));
        return s;
    }

    /**
     * 目录名去掉「(说明)」「（说明）」「(1)」「- 副本」这类装饰后的主体名字，
     * 用来判断「包内目录」与「配置目录」是不是同一个站点：
     * {@code dist(没有统一身份认证) (1)} → {@code dist}。
     */
    private static String folderRoot(String name) {
        String s = name == null ? "" : name.trim();
        s = s.replaceAll("\\s*[（(][^）)]*[）)]", "");
        s = s.replaceAll("(?i)\\s*-\\s*(副本|copy|bak)$", "");
        s = stripArchiveSuffix(s);
        return s.trim();
    }

    /** 本次算出的部署子目录是否需要写回配置（用户手选过，或与配置里的值不同时自愈 / 首次记录） */
    private static boolean folderNeedsPersist(DeployTarget t, String folder, String folderOverride) {
        if (ShellUtil.isNotBlank(folderOverride)) {
            return true;
        }
        if (ShellUtil.isBlank(folder)) {
            return false;
        }
        String current = t == null ? null : t.deployFolderName();
        return ShellUtil.isBlank(current) || !folder.trim().equals(current.trim());
    }

    private static boolean hasArchiveSuffix(String name) {
        return name != null && !name.equals(stripArchiveSuffix(name));
    }

    /**
     * 校验用户在弹窗里选定的部署子目录名：只能是单级目录名（不能含路径分隔符 / .. / 非法字符），
     * 最多 64 字符。空格允许（服务器上确实存在「dist(有统一身份认证) (1)」这种带空格的目录）。
     * 前端也会做同样校验，这里是兜底。
     */
    private static String checkedFolderName(String folder) {
        if (!isSafeFolderName(folder)) {
            throw new IllegalArgumentException("部署子目录名不合法：" + folder
                    + "（只能是单级目录名，不能含 / \\ .. 等字符）");
        }
        return folder.trim();
    }

    /** 目录名是否安全可用：单级、≤64 字符、不含 .. / 路径分隔符 / : * ? " &lt; &gt; | 换行制表符（空格允许） */
    private static boolean isSafeFolderName(String name) {
        String s = name == null ? "" : name.trim();
        return !s.isEmpty() && s.length() <= 64 && !s.contains("..")
                && !s.contains("/") && !s.contains("\\")
                && !s.matches(".*[:*?\"<>|\\r\\n\\t].*");
    }

    /** 前端压缩包格式：按<b>文件内容</b>识别，不信任扩展名（Windows 选择器会把 dist.7z 存成 dist.7z.zip） */
    private enum ArchiveFormat {
        ZIP(".zip"), SEVEN_Z(".7z"), NONE("");

        final String suffix;

        ArchiveFormat(String suffix) {
            this.suffix = suffix;
        }
    }

    private static final byte[] MAGIC_7Z = {0x37, 0x7A, (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C};

    /** 读文件头判断压缩包格式：zip（PK）、7z（37 7A BC AF 27 1C），其余返回 NONE */
    private static ArchiveFormat detectArchive(File f) {
        if (f == null || !f.isFile()) {
            return ArchiveFormat.NONE;
        }
        byte[] head = new byte[6];
        try (FileInputStream in = new FileInputStream(f)) {
            int n = in.read(head);
            if (n >= 4 && head[0] == 0x50 && head[1] == 0x4B
                    && (head[2] == 0x03 || head[2] == 0x05 || head[2] == 0x07)) {
                return ArchiveFormat.ZIP;
            }
            if (n >= 6) {
                boolean sevenZ = true;
                for (int i = 0; i < MAGIC_7Z.length; i++) {
                    if (head[i] != MAGIC_7Z[i]) {
                        sevenZ = false;
                        break;
                    }
                }
                if (sevenZ) {
                    return ArchiveFormat.SEVEN_Z;
                }
            }
        } catch (Exception ignored) {
            // 读不了按未知处理
        }
        return ArchiveFormat.NONE;
    }

    private static boolean isArchive(File f) {
        return detectArchive(f) != ArchiveFormat.NONE;
    }

    /** 发布后命令里「自动生成的解压模板」：cd X && unzip -o Y.zip && rm -f Y.zip（允许带 -d） */
    private static final Pattern AUTO_UNZIP_CMD = Pattern.compile(
            "^\\s*cd\\s+.*&&\\s*unzip\\s+-o\\s+(\\S+?)\\.zip\\s+(-d\\s+\\S+\\s+)?&&\\s*rm\\s+-f\\s+\\1\\.zip\\s*$");

    private static boolean isAutoUnzipCmd(String cmd) {
        return cmd != null && AUTO_UNZIP_CMD.matcher(cmd).matches();
    }

    /** 发布后命令里是否调用了 unzip（行首 unzip、sudo unzip，或 && 链里的 unzip） */
    private static boolean containsUnzipLine(String cmd) {
        if (cmd == null) {
            return false;
        }
        for (String line : cmd.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            if (t.matches("(?i)^(?:sudo\\s+)?unzip\\b.*") || t.matches("(?i).*&&\\s*(?:sudo\\s+)?unzip\\b.*")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 去掉「独立成行的 unzip 命令」，其余行原样保留。
     * 只删整行就是 unzip 的情况（{@code unzip -o dist.zip}），不动 {@code cd x && unzip ...} 这类复合行。
     */
    private static String stripUnzipLines(String cmd) {
        StringBuilder sb = new StringBuilder();
        for (String line : cmd.split("\n", -1)) {
            String t = line.trim();
            if (t.matches("(?i)^(?:sudo\\s+)?unzip\\b[^&|;]*$")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    /**
     * 手动上传压缩包且配置里没有部署子目录时，把推导出的目录名记进配置，
     * 让备份 / 清空 / 回滚 / 卡片展示都指向同一个目录（失败不影响本次发布）。
     * <p>旧版本会把 dist.7z.zip 记成 dist.7z，这类带压缩包后缀的脏值也在这里顺手纠正。
     */
    private DeployTarget rememberFrontendFolder(DeployTarget target, String folder) {
        return rememberFrontendFolder(target, folder, false);
    }

    /**
     * @param force 用户在弹窗里明确选了目录（例如「按本次压缩包名」）时为 true：
     *              即使配置里已有别的目录也要覆盖写回，否则会出现「传了 dist.zip 还一直发到旧目录」。
     */
    private DeployTarget rememberFrontendFolder(DeployTarget target, String folder, boolean force) {
        if (target == null || ShellUtil.isBlank(folder)) {
            return target;
        }
        // 有本机发布路径时目录由它决定，不往配置里写
        if (ShellUtil.isNotBlank(target.getFrontendPath())) {
            return target;
        }
        String current = target.deployFolderName();
        if (!force) {
            if (ShellUtil.isNotBlank(current) && !hasArchiveSuffix(current)) {
                return target; // 已有正常值，不动
            }
            if (ShellUtil.isNotBlank(current) && current.trim().equals(folder)) {
                return target;
            }
        } else if (ShellUtil.isNotBlank(current) && current.trim().equals(folder)) {
            return target;
        }
        try {
            DeployTarget patch = target.copy();
            patch.setFrontendFolder(folder);
            return targetStore.save(patch);
        } catch (Exception e) {
            log.warn("[前端发布] 记录部署子目录失败（忽略）: {}", e.getMessage());
            return target;
        }
    }

    /**
     * 后端发布步骤声明：发布前始终备份（旧 jar 备份到备份目录或 jar 包目录本身），
     * 步骤序列固定为 连接→目录→备份→上传→清理历史备份→停止→启动。
     */
    private void declareBackendSteps(DeployTask task, DeployTarget target, boolean restart) {
        if (restart) {
            task.declareSteps("连接服务器", "准备远程目录", "备份旧版本", "上传 jar 包", "清理历史备份", "停止应用", "启动应用");
        } else {
            task.declareSteps("连接服务器", "准备远程目录", "备份旧版本", "上传 jar 包", "清理历史备份", "（跳过重启）jar 已就位");
        }
    }

    /**
     * 前端发布步骤声明：始终备份旧版本；勾选「清空后更新」时在备份后插入「清空目标目录」步骤。
     *
     * @param srcIsZip 本次要上传的是不是现成的 zip（手动上传压缩包 / 选了 zip 文件），
     *                 用于把「上传」与「解压」两个步骤名说得更准确
     */
    private void declareFrontendSteps(DeployTask task, DeployTarget target, boolean srcIsZip) {
        String uploadStep = srcIsZip ? "上传压缩包"
                : (target.isZip() ? "压缩并上传静态资源" : "上传静态资源");
        boolean willUnzip = srcIsZip || target.isZip();
        List<String> steps = new ArrayList<>();
        steps.add("连接服务器");
        steps.add("准备远程目录");
        steps.add("备份旧版本");
        if (target.isClearBeforeDeploy()) {
            steps.add("清空目标目录");
        }
        steps.add(uploadStep);
        steps.add(willUnzip ? "解压 / 执行发布后命令" : "执行发布后命令");
        task.declareSteps(steps.toArray(new String[0]));
    }

    /** 手动备份：后端类型备份 jar 包，前端类型把发布目录打包成 tar.gz，异步返回任务 */
    public DeployTask backupAsync(String targetId) {
        DeployTarget target = resolveTarget(targetId);
        ServerConfig config = resolveConfig(targetId);
        DeployTask task = createTask(config, target, "BACKUP");
        if ("frontend".equals(target.getType())) {
            task.declareSteps("连接服务器", "备份发布目录");
        } else {
            task.declareSteps("连接服务器", "备份 jar 包");
        }
        final ServerConfig cfg = config;
        executor.submit(() -> doBackup(task, cfg, target));
        return task;
    }

    private void doBackup(DeployTask task, ServerConfig config, DeployTarget target) {
        SshSession session = null;
        try {
            long t = System.currentTimeMillis();
            stepStart(task, 0);
            log.info("[备份] 连接服务器 {}@{}:{} target={}", config.getUsername(), config.getHost(), config.effectivePort(), target.getName());
            session = sshService.open(config);
            stepDone(task, 0, true, config.getUsername() + "@" + config.getHost() + ":" + config.effectivePort(), t);

            t = System.currentTimeMillis();
            stepStart(task, 1);
            CommandResult r = exec(session, config, backupScript(target));
            boolean ok = r.isSuccess();
            stepDone(task, 1, ok, r.getOutput(), t);
            log.info("[备份] 结果: {}", r.getOutput());
            finishTask(task, config, target, "BACKUP", task.startTime, ok ? "备份完成" : "备份失败", ok);
        } catch (Exception e) {
            failTask(task, config, target, e);
        } finally {
            closeQuietly(session);
        }
    }

    // ---------------------------------------------------------------- 启停入口

    public DeployTask startAsync(String targetId) {
        ServerConfig config = resolveConfig(targetId);
        DeployTask task = createTask(config, resolveTarget(targetId), "START");
        task.declareSteps("连接服务器", "启动应用");
        final ServerConfig cfg = config;
        executor.submit(() -> doStart(task, cfg, resolveTarget(targetId)));
        return task;
    }

    public DeployTask stopAsync(String targetId) {
        ServerConfig config = resolveConfig(targetId);
        DeployTask task = createTask(config, resolveTarget(targetId), "STOP");
        task.declareSteps("连接服务器", "停止应用");
        final ServerConfig cfg = config;
        executor.submit(() -> doStop(task, cfg, resolveTarget(targetId)));
        return task;
    }

    public DeployTask restartAsync(String targetId) {
        ServerConfig config = resolveConfig(targetId);
        DeployTask task = createTask(config, resolveTarget(targetId), "RESTART");
        task.declareSteps("连接服务器", "停止应用", "启动应用");
        final ServerConfig cfg = config;
        executor.submit(() -> doRestart(task, cfg, resolveTarget(targetId)));
        return task;
    }

    public DeployTask rollbackAsync(String targetId, String backupName, boolean restart) {
        if (ShellUtil.isBlank(backupName) || backupName.contains("/") || backupName.contains("..")) {
            throw new IllegalArgumentException("备份文件名不合法");
        }
        ServerConfig config = resolveConfig(targetId);
        DeployTask task = createTask(config, resolveTarget(targetId), "ROLLBACK");
        DeployTarget target = resolveTarget(targetId);
        if ("frontend".equals(target.getType())) {
            // 前端类型：恢复发布目录 + 执行发布后命令（无 jar 进程，无需启停）
            task.declareSteps("连接服务器", "恢复备份目录", "执行发布后命令");
        } else if (restart) {
            task.declareSteps("连接服务器", "回滚 jar 包", "停止应用", "启动应用");
        } else {
            task.declareSteps("连接服务器", "回滚 jar 包");
        }
        final ServerConfig cfg = config;
        final String name = backupName.trim();
        executor.submit(() -> doRollback(task, cfg, target, name, restart));
        return task;
    }

    // ---------------------------------------------------------------- 后台执行体

    private void doDeploy(DeployTask task, ServerConfig config, DeployTarget target,
                          LinkedHashMap<String, File> jars, boolean restart, String sourceDesc) {
        SshSession session = null;
        try {
            // 0. 连接
            long t = System.currentTimeMillis();
            stepStart(task, 0);
            log.info("[发布] 连接服务器 {}@{}:{}", config.getUsername(), config.getHost(), config.effectivePort());
            session = sshService.open(config);
            stepDone(task, 0, true, config.getUsername() + "@" + config.getHost() + ":" + config.effectivePort(), t);

            // 1. 目录准备
            t = System.currentTimeMillis();
            stepStart(task, 1);
            log.info("[发布] 准备远程目录 remoteDir={} confDir={} backupDir={}", target.getRemoteDir(),
                    target.getConfDir(), target.effectiveBackupDir());
            // conf 目录仅在显式配置时创建（留空时默认 remoteDir/conf，由 conf 上传时按需创建）
            String confMk = ShellUtil.isNotBlank(target.getConfDir())
                    ? " " + ShellUtil.quote(target.effectiveConfDir()) : "";
            // 日志目录同理：使用自定义启动命令且命令不写日志文件时不创建；error 日志目录仅在显式配置时创建
            String logMk = logDirMk(target);
            // 备份目录不在这里强制创建：填了但不可写时由备份脚本回退到 jar 包目录，不能因此让整个发布失败
            CommandResult mk = exec(session, config, "mkdir -p " + ShellUtil.quote(target.getRemoteDir())
                    + confMk
                    + logMk);
            if (!mk.isSuccess()) {
                stepDone(task, 1, false, mk.getOutput(), t);
                log.error("[发布] 创建远程目录失败: {}", mk.getOutput());
                finishTask(task, config, target, "DEPLOY", task.startTime, "创建远程目录失败", false);
                return;
            }
            stepDone(task, 1, true, target.getRemoteDir(), t);

            // 2. 备份旧版本（始终执行：jar / conf 文件都会先备份一份）
            t = System.currentTimeMillis();
            stepStart(task, 2);
            log.info("[发布] 备份旧版本 jar，备份位置: {}", target.effectiveBackupDir());
            // 只备份本配置的 jar：配置登记过的 + 本次要传的（不做整目录通配）
            CommandResult backup = exec(session, config,
                    backupScript(target, target.deployFolderName(), new ArrayList<String>(jars.keySet())));
            stepDone(task, 2, backup.isSuccess(), backup.getOutput(), t);
            log.info("[发布] 备份结果: {}", backup.getOutput());

            // 3. 上传新包（带进度；自定义部署可一次上传多个 jar，逐个传输后统一重启一次）
            final int uploadIdx = 3;
            t = System.currentTimeMillis();
            stepStart(task, uploadIdx);
            log.info("[发布] 开始上传 {} → {}", sourceDesc, target.getRemoteDir());
            // 先 SFTP 到中转目录（默认 /tmp，登录用户必能写入；可通过 deploy.staging-dir 改到非 /tmp），
            // 再用 exec 把包移动到目标路径。
            // 这样在需要 root 权限的目录（如 /opt）下，只要开启 su，移动会以 root 身份完成，
            // 避免直接以登录账号 SFTP 到目标目录而报 Permission denied。
            String deployStaging = session.stagingPath("deploy-staging");
            session.mkdirs(deployStaging);
            List<String> uploadedNames = new ArrayList<String>();
            StringBuilder uploadedDetail = new StringBuilder();
            long grandTotal = 0L;
            for (File f : jars.values()) {
                grandTotal += f.length();
            }
            long transferred = 0L;
            int seq = 0;
            for (Map.Entry<String, File> entry : jars.entrySet()) {
                seq++;
                String remoteName = entry.getKey();
                File local = entry.getValue();
                String dest = target.jarPath(remoteName);
                String label = jars.size() > 1 ? ("（" + seq + "/" + jars.size() + " " + remoteName + "）") : null;
                String staging = deployStaging + "/" + UUID.randomUUID().toString().replace("-", "") + ".jar";
                session.upload(local, staging, uploadMonitor(task, uploadIdx, grandTotal, transferred, local.length(), label));
                CommandResult mv = exec(session, config, "cp -f " + ShellUtil.quote(staging)
                        + " " + ShellUtil.quote(dest) + " && echo MOVED && rm -f " + ShellUtil.quote(staging));
                boolean moved = mv.isSuccess() && mv.getOutput().contains("MOVED");
                String detail = sourceDesc + " → " + dest + "（" + readableSize(local.length()) + "）";
                if (!moved) {
                    String hint = ShellUtil.isNotBlank(mv.getOutput()) ? mv.getOutput().trim() : "移动失败（未返回 MOVED）";
                    if (hint.toLowerCase().contains("permission denied")) {
                        hint = config.isSuEnabled()
                                ? "目标目录写权限不足（Permission denied）：su 切换后仍未获得写权限，请检查 su 密码是否正确、目标目录属主是否允许该用户写入。"
                                : "目标目录写权限不足（Permission denied）：登录账号对 " + target.getRemoteDir()
                                + " 没有写权限。请在服务器配置中开启「登录后 su 切换到 root」后重试。";
                    }
                    stepDone(task, uploadIdx, false, detail + "；" + hint, t);
                    log.error("[发布] 上传/移动失败: {}", detail + "；" + hint);
                    finishTask(task, config, target, "DEPLOY", task.startTime, "上传失败：" + hint, false);
                    return;
                }
                uploadedNames.add(remoteName);
                transferred += local.length();
                if (uploadedDetail.length() > 0) {
                    uploadedDetail.append("、");
                }
                uploadedDetail.append(remoteName).append("（").append(readableSize(local.length())).append("）");
                log.info("[发布] 已就位: {}", detail);
            }
            // 自定义部署：把本次上传的 jar 名记入配置，供后续停止 / 启动 / 备份 / 回滚识别多包
            if (target.isCustomDeploy() && !uploadedNames.isEmpty()) {
                try {
                    targetStore.addJarNames(target.getId(), uploadedNames);
                    DeployTarget latest = targetStore.get(target.getId());
                    if (latest != null) {
                        target.setJarNames(latest.getJarNames());
                    }
                } catch (Exception ex) {
                    log.warn("[发布] 记录 jar 列表失败[{}]: {}", target.getId(), ex.getMessage());
                }
            }
            // 记录「本版本」备份：把本次上传的 jar 复制到备份目录（<jar名>.<TS>），
            // 历史版本里能看到本次发布的这一版，回退时整组还原这几个 jar
            String snapTs = "";
            if (!uploadedNames.isEmpty()) {
                try {
                    CommandResult snap = exec(session, config, versionSnapshotScript(target, uploadedNames));
                    snapTs = shellVar(snap.getOutput(), "SNAPSHOT_TS");
                    log.info("[发布] 记录本版本备份: {}", ShellUtil.abbreviate(snap.getOutput(), 500));
                } catch (Exception ex) {
                    log.warn("[发布] 记录本版本备份失败: {}", ex.getMessage());
                }
            }
            stepDone(task, uploadIdx, true, sourceDesc + " → " + target.getRemoteDir() + "：" + uploadedDetail
                    + (snapTs.isEmpty() ? "" : "\n已记录本版本备份（备份目录内 *." + snapTs + "），可在「历史版本」整组回退"), t);

            // 4. 清理历史备份（保留最近 keep-backup-count 个版本）
            final int cleanIdx = 4;
            t = System.currentTimeMillis();
            stepStart(task, cleanIdx);
            CommandResult clean = exec(session, config, cleanBackupScript(target));
            stepDone(task, cleanIdx, clean.isSuccess(), "保留最近 " + properties.getKeepBackupCount() + " 个版本", t);
            log.info("[发布] 清理历史备份，保留最近 {} 个版本，结果: {}", properties.getKeepBackupCount(), clean.getOutput());

            // 5/6. 重启
            final int stopIdx = 5;
            final int startIdx = 6;
            if (restart) {
                log.info("[发布] 开始停止并启动应用 target={}", target.getName());
                doStopSteps(task, session, config, target, stopIdx);
                doStartSteps(task, session, config, target, startIdx);
                finishTask(task, config, target, "DEPLOY", task.startTime,
                        taskAllOk(task) ? "发布完成" : "发布过程中存在失败步骤", taskAllOk(task));
            } else {
                stepStart(task, stopIdx);
                stepDone(task, stopIdx, true, "本次未勾选重启，jar 已就位", 0);
                finishTask(task, config, target, "DEPLOY", task.startTime, "发布完成", true);
            }
        } catch (Exception e) {
            failTask(task, config, target, e);
        } finally {
            closeQuietly(session);
            // 分片上传产生的合并产物位于 uploadDir/chunks/ 下、批量上传产生的临时目录位于 uploadDir/.../<批次>/ 下，
            // 发布（SFTP 已传至目标服务器）后清理，避免磁盘堆积
            for (File f : jars.values()) {
                cleanupLocalTemp(f);
            }
        }
    }

    /** 清理上传流程在本地产生的临时文件（分片合并产物 / 批量上传批次目录），非临时文件不动 */
    private void cleanupLocalTemp(File file) {
        if (file == null) {
            return;
        }
        String path = file.getAbsolutePath();
        try {
            if (path.contains(File.separator + "chunks" + File.separator)) {
                deleteRecursive(file.getParentFile());
            } else if (file.getParentFile() != null && file.getParentFile().getName().endsWith("-batch")) {
                deleteRecursive(file.getParentFile());
            }
        } catch (Exception ignored) {
            // 清理失败不影响主流程
        }
    }

    // ---------------------------------------------------------------- 前端静态资源发布

    private void doFrontendDeploy(DeployTask task, ServerConfig config, DeployTarget target, File src, String folderName) {
        SshSession session = null;
        File zipFile = null;
        // 本次实际使用的部署子目录要记进配置：否则备份列表 / 回滚 / 清空会按「发布目录本身」去找，
        // 出现「服务器上有 dist.xxx.tar.gz，但历史版本页空空如也」的情况（手动上传 zip 时尤其常见）。
        target = rememberFrontendFolder(target, folderName);
        // 步骤序列：连接→目录→备份→（清空）→上传→发布后命令。
        // 备份步骤固定存在，清空步骤由「清空后更新」开关决定（会使后续步骤索引后移）
        int idx = 2;
        final int backupIdx = idx++;
        final int cleanIdx = target.isClearBeforeDeploy() ? idx++ : -1;
        final int uploadIdx = idx++;
        final int postIdx = idx;
        try {
            // 0. 连接
            long t = System.currentTimeMillis();
            stepStart(task, 0);
            log.info("[前端发布] 连接服务器 {}@{}:{}", config.getUsername(), config.getHost(), config.effectivePort());
            session = sshService.open(config);
            stepDone(task, 0, true, config.getUsername() + "@" + config.getHost() + ":" + config.effectivePort(), t);

            // 1. 准备远程目录
            t = System.currentTimeMillis();
            stepStart(task, 1);
            CommandResult mk = exec(session, config, "mkdir -p " + ShellUtil.quote(target.getRemoteDir()));
            if (!mk.isSuccess()) {
                stepDone(task, 1, false, mk.getOutput(), t);
                finishTask(task, config, target, "DEPLOY", task.startTime, "创建远程目录失败", false);
                return;
            }
            stepDone(task, 1, true, target.getRemoteDir(), t);

            // 2. 备份旧版本（始终执行；把发布目录打包成 tar.gz，未配置备份目录时就地存在发布目录下）
            t = System.currentTimeMillis();
            stepStart(task, backupIdx);
            CommandResult backup = exec(session, config, backupScript(target, folderName));
            stepDone(task, backupIdx, backup.isSuccess(), backup.getOutput(), t);

            // 2.5 清空目标目录（可选：勾选「清空后更新」时直接删除发布目录/文件夹名整个目录，再重建空目录）
            if (target.isClearBeforeDeploy()) {
                t = System.currentTimeMillis();
                stepStart(task, cleanIdx);
                CommandResult clean = exec(session, config, cleanFrontendScript(target, folderName));
                stepDone(task, cleanIdx, clean.isSuccess(), clean.getOutput(), t);
            }

            // 3. 上传
            t = System.currentTimeMillis();
            stepStart(task, uploadIdx);
            String remoteBase = trimSlash(target.getRemoteDir());
            // 本次上传的源文件本身就是压缩包吗（按内容判断，扩展名不可信：dist.7z 可能被存成 dist.7z.zip）
            ArchiveFormat srcFmt = detectArchive(src);
            boolean srcArchive = srcFmt != ArchiveFormat.NONE;
            // 本次是否在服务器上留下了压缩包（留了就要在最后解压，无论来源是上传的压缩包还是现场打包的）
            String uploadedZipName = null;
            ArchiveFormat uploadedFmt = ArchiveFormat.NONE;
            // 解压后最终要落到的子目录名（发布目录/<这个>），与备份 / 清空步骤使用同一个目录
            String zipFolderName = null;
            // 上传的本身就是压缩包时，即使没勾「压缩成 zip」也按压缩包方式处理，否则会原样落一个压缩包到发布目录
            boolean uploadAsZip = target.isZip() || srcArchive;
            if (uploadAsZip) {
                // 包名取部署子目录名（如 web.zip）：优先本机发布路径末级目录名，
                // 没有本机发布路径时取上传的压缩包文件名；后缀按真实格式，7z 就传 web.7z
                zipFolderName = ShellUtil.isNotBlank(folderName) ? folderName.trim() : "app";
                uploadedFmt = srcArchive ? srcFmt : ArchiveFormat.ZIP;
                String remoteZip = remoteBase + "/" + zipFolderName + uploadedFmt.suffix;
                SftpProgressMonitor mon;
                long total;
                if (srcArchive) {
                    // 用户上传的本身就是压缩包：直接作为 <folder>.zip / <folder>.7z 上传，
                    // 避免二次打包导致 zip 套 zip（内容格式与扩展名不一致时也能正确解压）
                    zipFile = null;
                    total = src.length();
                    mon = frontendMonitor(task, uploadIdx, total);
                    session.uploadViaStaging(src, remoteZip, mon);
                } else {
                    // 打成 <folder>.zip 上传到发布目录
                    String name = lastSegment(src.getName());
                    zipFile = File.createTempFile("fe-" + name + "-", ".zip");
                    zipPath(src, zipFile);
                    total = zipFile.length();
                    mon = frontendMonitor(task, uploadIdx, total);
                    session.uploadViaStaging(zipFile, remoteZip, mon);
                }
                uploadedZipName = lastSegment(remoteZip);
                stepDone(task, uploadIdx, true,
                        "已上传 " + readableSize(total) + " → " + remoteZip
                                + (srcArchive && !remoteZip.toLowerCase().endsWith(src.getName().toLowerCase())
                                ? "（原始文件名 " + src.getName() + "，按内容识别为 "
                                + (uploadedFmt == ArchiveFormat.SEVEN_Z ? "7z" : "zip") + "）" : ""), t);
            } else {
                // 直接递归上传整个目录 / 单文件到发布目录
                if (src.isFile()) {
                    long total = src.length();
                    SftpProgressMonitor mon = frontendMonitor(task, uploadIdx, total);
                    String dest = remoteBase + "/" + src.getName();
                    session.uploadViaStaging(src, dest, mon);
                    stepDone(task, uploadIdx, true,
                            "已上传 " + readableSize(total) + " → " + dest, t);
                } else {
                    long total = dirSize(src);
                    SftpProgressMonitor mon = dirMonitor(task, uploadIdx, total);
                    uploadDir(session, config, src, remoteBase, task, uploadIdx, mon);
                    stepDone(task, uploadIdx, true,
                            "已上传目录 " + src.getAbsolutePath() + " → " + remoteBase
                                    + "（" + readableSize(total) + "）", t);
                }
            }

            // 4. 解压 + 发布后命令。
            //    之前只要配置了「发布后命令」就直接执行，上传 7z 时命令里的 unzip 必然失败（返回码 9），
            //    却因「前端发布命令失败也视为完成」被吞掉，结果目录里根本没解压。
            //    现在：没命令 / 命令是自动生成的 unzip 模板 / 本次是 7z 而命令里含 unzip 时，
            //    先由内置脚本按真实格式解压，再决定是否执行（或过滤后执行）原命令。
            t = System.currentTimeMillis();
            stepStart(task, postIdx);
            String post = target.getFrontendPostCmd();
            boolean postHasUnzip = containsUnzipLine(post);
            boolean needBuiltinUnzip = uploadedZipName != null
                    && (ShellUtil.isBlank(post) || isAutoUnzipCmd(post)
                    || (uploadedFmt == ArchiveFormat.SEVEN_Z && postHasUnzip));
            StringBuilder detail = new StringBuilder();
            boolean unzipped = false;
            if (needBuiltinUnzip) {
                // zip 才解析内部结构：只有一层同名目录时直接解到发布目录，根上就是文件时解到「发布目录/文件夹名」
                String topDir = uploadedFmt == ArchiveFormat.ZIP
                        ? (srcArchive ? zipTopLevelDir(src) : zipFolderName) : null;
                CommandResult r = exec(session, config,
                        unzipScript(remoteBase, uploadedZipName, zipFolderName, topDir, uploadedFmt));
                String out = ShellUtil.abbreviate(r.getOutput(), 1000);
                String fmtName = uploadedFmt == ArchiveFormat.SEVEN_Z ? "7z" : "zip";
                unzipped = r.isSuccess();
                detail.append(unzipped
                        ? "已按实际格式（" + fmtName + "）解压到 " + remoteBase + "/" + zipFolderName
                        : "自动解压失败（" + uploadedZipName + "，格式 " + fmtName + "）");
                detail.append('\n').append(out);
                log.info("[前端发布] 解压 {}（{}）到 {}/{} 结果: {}",
                        uploadedZipName, fmtName, remoteBase, zipFolderName, unzipped);
                if (!unzipped) {
                    // 解压失败不能算发布成功，否则用户会以为静态资源已更新
                    stepDone(task, postIdx, false, detail.toString(), t);
                    finishTask(task, config, target, "DEPLOY", task.startTime,
                            "发布完成，但解压失败（请检查服务器是否安装 unzip / 7z 命令）", false);
                    return;
                }
            }
            if (ShellUtil.isBlank(post)) {
                if (!unzipped) {
                    detail.append("未配置发布后命令，跳过");
                }
            } else if (isAutoUnzipCmd(post) && unzipped) {
                detail.append("\n发布后命令是自动生成的 unzip 模板，已由内置解压替代，未重复执行");
            } else {
                // 本次是 7z 且命令里有 unzip 行：内置解压已完成，跳过这些必然失败的行，其余命令照常执行
                boolean skipUnzipLines = unzipped && uploadedFmt == ArchiveFormat.SEVEN_Z && postHasUnzip;
                String cmd = skipUnzipLines ? stripUnzipLines(post) : post;
                if (ShellUtil.isBlank(cmd)) {
                    detail.append("\n发布后命令只有 unzip，7z 包已由系统解压，命令已跳过");
                } else {
                    CommandResult r = exec(session, config, cmd);
                    // 前端发布：文件已推送完成，发布后命令（reload / 复制等）无论返回码如何均视为发布成功，
                    // 仅在说明中记录返回码与输出，避免附加命令报错导致整体误判失败。
                    detail.append('\n').append(r.isSuccess() ? ShellUtil.abbreviate(r.getOutput(), 1000)
                            : "发布后命令返回码 " + r.getExitCode() + "（已忽略，视为发布完成）\n"
                                    + ShellUtil.abbreviate(r.getOutput(), 1000));
                    if (skipUnzipLines) {
                        detail.append("\n注意：本次上传的是 7z，发布后命令里的 unzip 行已自动跳过"
                                + "（unzip 解不了 7z），建议从配置中删掉该行");
                    }
                }
            }
            stepDone(task, postIdx, true, detail.toString(), t);
            finishTask(task, config, target, "DEPLOY", task.startTime, "发布完成", true);
        } catch (Exception e) {
            failTask(task, config, target, e);
        } finally {
            closeQuietly(session);
            if (zipFile != null) {
                try {
                    zipFile.delete();
                } catch (Exception ignored) {
                    // 忽略
                }
            }
        }
    }

    /** 目录递归上传：在远程保持相同相对结构 */
    private void uploadDir(SshSession session, ServerConfig config, File localDir, String remoteDir,
                           DeployTask task, int uploadIdx, SftpProgressMonitor monitor) throws Exception {
        File[] children = localDir.listFiles();
        if (children == null) {
            return;
        }
        for (File c : children) {
            String remote = remoteDir + "/" + c.getName();
            if (c.isDirectory()) {
                exec(session, config, "mkdir -p " + ShellUtil.quote(remote));
                uploadDir(session, config, c, remote, task, uploadIdx, monitor);
            } else {
                // 目标目录可能需 root 才有写权限，走中转目录 + su 提权复制
                session.uploadViaStaging(c, remote, monitor);
            }
        }
    }

    /** 把文件或目录压缩成 zip（目录递归，条目为相对路径） */
    private void zipPath(File src, File zipFile) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(zipFile);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            if (src.isFile()) {
                addZipEntry(zos, src, src.getName());
            } else {
                addZipDir(zos, src, src.getName());
            }
        }
    }

    private void addZipDir(ZipOutputStream zos, File dir, String base) throws Exception {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File c : children) {
            String entry = base + "/" + c.getName();
            if (c.isDirectory()) {
                zos.putNextEntry(new ZipEntry(entry + "/"));
                zos.closeEntry();
                addZipDir(zos, c, entry);
            } else {
                addZipEntry(zos, c, entry);
            }
        }
    }

    private void addZipEntry(ZipOutputStream zos, File file, String entryName) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            zos.putNextEntry(new ZipEntry(entryName));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                zos.write(buf, 0, n);
            }
            zos.closeEntry();
        }
    }

    /**
     * 后端 jar 上传进度监控（服务器→目标服务器）：总大小用本地文件大小（已落盘，可靠），
     * 据此算出可信百分比，再结合已传字节与耗时算出实时速度，通过 SSE step 推送给前端 uploadBox 展示。
     *
     * @param label 多包上传时的额外标识，如「（2/3 order.jar）」，单包传 null
     */
    private SftpProgressMonitor uploadMonitor(DeployTask task, int idx, final long grandTotal, final long offset,
                                              final long fileBytes, final String label) {
        return new SftpProgressMonitor() {
            private long sum = 0;
            private long start = System.currentTimeMillis();
            private long lastPush = 0;

            private String head() {
                return "文件已上传到本服务，服务端正在传输到目标服务器" + (label == null ? "" : label) + "… 已传 ";
            }

            public void init(int op, String src, String dest, long max) {
                sum = 0;
                start = System.currentTimeMillis();
                lastPush = start;
                log.info("[发布] 服务端开始向目标服务器传输 jar{}{}", label == null ? "" : label,
                        "（" + readableSize(fileBytes) + "）");
                stepProgress(task, idx, 0, 0,
                        head() + readableSize(offset) + " / " + readableSize(grandTotal));
            }

            public boolean count(long c) {
                sum += c;
                long now = System.currentTimeMillis();
                long elapsed = (now - start) / 1000;
                long bps = elapsed > 0 ? sum / elapsed : 0;
                long done = offset + sum;
                int pct = grandTotal > 0 ? (int) Math.min(100, done * 100 / grandTotal) : 0;
                // 每约 300ms 推送一次，避免高频 SSE 消息
                if (now - lastPush >= 300 || pct >= 100) {
                    lastPush = now;
                    stepProgress(task, idx, pct, bps,
                            head() + readableSize(done) + " / " + readableSize(grandTotal));
                    log.info("[发布] 服务端已传输 {} / {}（{}%） {}", readableSize(done),
                            readableSize(grandTotal), pct, formatSpeed(bps));
                }
                return true;
            }

            public void end() {
                log.info("[发布] 服务端传输完成，本包 {} 共 {}", readableSize(fileBytes), readableSize(sum));
            }
        };
    }

    /** 前端上传通用的进度监控（仅展示百分比与速度，不依赖 jar 路径） */
    private SftpProgressMonitor frontendMonitor(DeployTask task, int idx, long totalBytes) {
        return new SftpProgressMonitor() {
            private long sum = 0;
            private long start = System.currentTimeMillis();
            private long lastPush = 0;

            public void init(int op, String src, String dest, long max) {
                sum = 0;
                start = System.currentTimeMillis();
                lastPush = start;
                stepProgress(task, idx, 0, 0,
                        "文件已上传到本服务，服务端正在传输到目标服务器… 已传 0B / " + readableSize(totalBytes));
            }

            public boolean count(long c) {
                sum += c;
                long now = System.currentTimeMillis();
                long elapsed = (now - start) / 1000;
                long bps = elapsed > 0 ? sum / elapsed : 0;
                int pct = totalBytes > 0 ? (int) Math.min(100, sum * 100 / totalBytes) : 0;
                if (now - lastPush >= 300 || pct >= 100) {
                    lastPush = now;
                    stepProgress(task, idx, pct, bps,
                            "文件已上传到本服务，服务端正在传输到目标服务器… 已传 "
                                    + readableSize(sum) + " / " + readableSize(totalBytes));
                }
                return true;
            }

            public void end() {
                // no-op
            }
        };
    }

    /** 目录递归上传的共享进度 monitor：跨文件累计已传字节，init 不重置累计值 */
    private SftpProgressMonitor dirMonitor(DeployTask task, int idx, long totalBytes) {
        return new SftpProgressMonitor() {
            private long sum = 0;
            private long start = 0;
            private long lastPush = 0;

            public void init(int op, String src, String dest, long max) {
                if (start == 0) {
                    start = System.currentTimeMillis();
                    lastPush = start;
                }
            }

            public boolean count(long c) {
                sum += c;
                long now = System.currentTimeMillis();
                long elapsed = (now - start) / 1000;
                long bps = elapsed > 0 ? sum / elapsed : 0;
                int pct = totalBytes > 0 ? (int) Math.min(100, sum * 100 / totalBytes) : 0;
                if (now - lastPush >= 300 || pct >= 100) {
                    lastPush = now;
                    stepProgress(task, idx, pct, bps,
                            "文件已上传到本服务，服务端正在传输到目标服务器… 已传 "
                                    + readableSize(sum) + " / " + readableSize(totalBytes));
                }
                return true;
            }

            public void end() {
                // no-op
            }
        };
    }

    /** 递归统计文件或目录的总字节数（用于目录上传的进度总量） */
    private static long dirSize(File f) {
        if (f == null || !f.exists()) {
            return 0;
        }
        if (f.isFile()) {
            return f.length();
        }
        File[] children = f.listFiles();
        if (children == null) {
            return 0;
        }
        long sum = 0;
        for (File c : children) {
            sum += dirSize(c);
        }
        return sum;
    }

    private static String lastSegment(String name) {
        if (name == null) {
            return "app";
        }
        int i = name.lastIndexOf('/');
        int j = name.lastIndexOf('\\');
        int k = Math.max(i, j);
        return k >= 0 ? name.substring(k + 1) : name;
    }

    private static String trimSlash(String dir) {
        if (dir == null) {
            return "";
        }
        String d = dir.trim();
        while (d.length() > 1 && d.endsWith("/")) {
            d = d.substring(0, d.length() - 1);
        }
        return d;
    }

    /** 前端发布目录：发布目录/部署子目录名；子目录名为空时就是发布目录本身 */
    private static String frontendDir(DeployTarget t, String folder) {
        String base = trimSlash(t.getRemoteDir());
        return ShellUtil.isNotBlank(folder) ? base + "/" + trimSlash(folder) : base;
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }

    private void doStart(DeployTask task, ServerConfig config, DeployTarget target) {
        SshSession session = null;
        try {
            long t = System.currentTimeMillis();
            stepStart(task, 0);
            log.info("[启动] 连接服务器 {}@{}:{} target={}", config.getUsername(), config.getHost(), config.effectivePort(), target.getName());
            session = sshService.open(config);
            stepDone(task, 0, true, config.getUsername() + "@" + config.getHost() + ":" + config.effectivePort(), t);
            doStartSteps(task, session, config, target, 1);
            log.info("[启动] 执行结果: {}", taskAllOk(task) ? "启动成功" : "启动失败");
            finishTask(task, config, target, "START", task.startTime, taskAllOk(task) ? "启动成功" : "启动失败", taskAllOk(task));
        } catch (Exception e) {
            log.error("[启动] 异常: {}", e.getMessage());
            failTask(task, config, target, e);
        } finally {
            closeQuietly(session);
        }
    }

    private void doStop(DeployTask task, ServerConfig config, DeployTarget target) {
        SshSession session = null;
        try {
            long t = System.currentTimeMillis();
            stepStart(task, 0);
            log.info("[停止] 连接服务器 {}@{}:{} target={}", config.getUsername(), config.getHost(), config.effectivePort(), target.getName());
            session = sshService.open(config);
            stepDone(task, 0, true, config.getUsername() + "@" + config.getHost() + ":" + config.effectivePort(), t);
            doStopSteps(task, session, config, target, 1);
            log.info("[停止] 执行结果: {}", taskAllOk(task) ? "已停止" : "停止失败");
            finishTask(task, config, target, "STOP", task.startTime, taskAllOk(task) ? "已停止" : "停止失败", taskAllOk(task));
        } catch (Exception e) {
            log.error("[停止] 异常: {}", e.getMessage());
            failTask(task, config, target, e);
        } finally {
            closeQuietly(session);
        }
    }

    private void doRestart(DeployTask task, ServerConfig config, DeployTarget target) {
        SshSession session = null;
        try {
            long t = System.currentTimeMillis();
            stepStart(task, 0);
            log.info("[重启] 连接服务器 {}@{}:{} target={}", config.getUsername(), config.getHost(), config.effectivePort(), target.getName());
            session = sshService.open(config);
            stepDone(task, 0, true, config.getUsername() + "@" + config.getHost() + ":" + config.effectivePort(), t);
            doStopSteps(task, session, config, target, 1);
            doStartSteps(task, session, config, target, 2);
            log.info("[重启] 执行结果: {}", taskAllOk(task) ? "重启成功" : "重启失败");
            finishTask(task, config, target, "RESTART", task.startTime, taskAllOk(task) ? "重启成功" : "重启失败", taskAllOk(task));
        } catch (Exception e) {
            log.error("[重启] 异常: {}", e.getMessage());
            failTask(task, config, target, e);
        } finally {
            closeQuietly(session);
        }
    }

    private void doRollback(DeployTask task, ServerConfig config, DeployTarget target, String backupName, boolean restart) {
        SshSession session = null;
        try {
            long t = System.currentTimeMillis();
            stepStart(task, 0);
            log.info("[回滚] 连接服务器 {}@{}:{} target={} backup={} restart={}", config.getUsername(), config.getHost(), config.effectivePort(), target.getName(), backupName, restart);
            session = sshService.open(config);
            stepDone(task, 0, true, config.getUsername() + "@" + config.getHost() + ":" + config.effectivePort(), t);

            if ("frontend".equals(target.getType())) {
                doFrontendRollback(task, session, config, target, backupName);
            } else {
                // 后端：备份名带 <jar名>.<时间戳> 时按「版本」整组还原 ——
                // 一次上传的多个 jar 共用同一时间戳，回退要把这一版的 jar 全部还原，
                // 而不是只还原点中的那一个（否则多 jar 应用会变成新旧混搭）。
                String ts = versionStampOf(backupName);
                t = System.currentTimeMillis();
                stepStart(task, 1);
                CommandResult cr = exec(session, config, rollbackVersionScript(target, backupName, ts));
                boolean ok = cr.isSuccess() && cr.getOutput().contains("ROLLBACK_OK");
                List<String> restored = restoredNames(cr.getOutput());
                String detail;
                if (!ok) {
                    detail = cr.getOutput();
                } else if (restored.isEmpty()) {
                    detail = backupName + " → " + target.jarPath();
                } else {
                    detail = "已还原 " + restored.size() + " 个 jar：" + joinNames(restored)
                            + (ts == null ? "" : "（版本 " + ts + "）");
                }
                stepDone(task, 1, ok, detail, t);
                log.info("[回滚] 回滚结果: {}", detail);
                if (ok && !restored.isEmpty()) {
                    // 多 jar 配置：删掉这一版里没有的旧 jar（换过包名时旧文件会残留），
                    // 并把配置的 jar 列表改成这一版，保证状态查询 / 停止 / 日志路径都指向实际文件
                    if (target.isCustomDeploy()) {
                        List<String> stale = new ArrayList<String>();
                        for (String n : jarNamesOf(target)) {
                            if (ShellUtil.isNotBlank(n) && !restored.contains(n)) {
                                stale.add(n);
                            }
                        }
                        if (!stale.isEmpty()) {
                            StringBuilder rm = new StringBuilder();
                            for (String n : stale) {
                                rm.append("rm -f ").append(ShellUtil.quote(target.jarPath(n))).append("\n");
                            }
                            exec(session, config, rm.toString());
                            log.info("[回滚] 已移除本版本之外的旧 jar: {}", joinNames(stale));
                            detail = detail + "\n已移除旧版本残留：" + joinNames(stale);
                            task.step(1).detail = detail;
                            task.emitStep(task.step(1));
                        }
                    }
                    try {
                        targetStore.setJarNames(target.getId(), restored);
                        DeployTarget latest = targetStore.get(target.getId());
                        if (latest != null) {
                            target.setJarNames(latest.getJarNames());
                        }
                    } catch (Exception ex) {
                        log.warn("[回滚] 同步 jar 列表失败[{}]: {}", target.getId(), ex.getMessage());
                    }
                }

                if (ok && restart) {
                    doStopSteps(task, session, config, target, 2);
                    doStartSteps(task, session, config, target, 3);
                }
            }
            finishTask(task, config, target, "ROLLBACK", task.startTime,
                    taskAllOk(task) ? "回滚完成" : "回滚失败", taskAllOk(task));
        } catch (Exception e) {
            log.error("[回滚] 异常: {}", e.getMessage());
            failTask(task, config, target, e);
        } finally {
            closeQuietly(session);
        }
    }

    /** 前端类型回滚：tar 解压备份覆盖前端文件夹（remoteDir/本机发布路径末级目录名，推导文件夹名为空时为 remoteDir），随后执行「发布后命令」 */
    private void doFrontendRollback(DeployTask task, SshSession session, ServerConfig config, DeployTarget target,
                                    String backupName) {
        long t = System.currentTimeMillis();
        stepStart(task, 1);
        String restoreDir = frontendRestoreDir(target, backupName);
        // 备份包可能在配置的备份目录，也可能在发布目录（配置目录不可用时的回退位置）
        CommandResult cr = exec(session, config, "mkdir -p " + ShellUtil.quote(restoreDir) + "\n"
                + locateBackupCommand(target, backupName)
                + "if [ -z \"$BF\" ]; then echo '备份文件不存在: " + backupName + "'; exit 1; fi\n"
                + "tar xzf \"$BF\" -C " + ShellUtil.quote(restoreDir)
                + " && echo ROLLBACK_OK\n");
        boolean ok = cr.isSuccess() && cr.getOutput().contains("ROLLBACK_OK");
        stepDone(task, 1, ok, ok ? backupName + " → " + restoreDir : cr.getOutput(), t);
        log.info("[回滚] 前端目录回滚结果: {}（目标 {}）", ok ? "成功" : cr.getOutput(), restoreDir);

        t = System.currentTimeMillis();
        stepStart(task, 2);
        String post = target.getFrontendPostCmd();
        if (ShellUtil.isBlank(post)) {
            stepDone(task, 2, true, "未配置发布后命令，跳过", t);
            return;
        }
        CommandResult r = exec(session, config, post);
        stepDone(task, 2, r.isSuccess(), r.getOutput(), t);
    }

    // ---------------------------------------------------------------- 步骤辅助

    private void doStopSteps(DeployTask task, SshSession session, ServerConfig config, DeployTarget target, int idx) {
        long t = System.currentTimeMillis();
        stepStart(task, idx);
        log.info("[停止] 执行停止脚本 target={} jar={}", target.getName(), target.jarPath());
        CommandResult stop = exec(session, config, stopScript(target));
        String out = stop.getOutput();
        boolean ok = stop.isSuccess() && !out.contains("KILL_FAILED");
        String detail;
        if (out.contains("NOT_RUNNING")) {
            detail = "进程未在运行，跳过停止";
        } else if (out.contains("FORCE_KILLED")) {
            detail = "优雅停止超时，已 kill -9 强制结束";
        } else if (out.contains("STOPPED")) {
            detail = "进程已正常退出";
        } else {
            detail = ShellUtil.abbreviate(out, 1000);
        }
        log.info("[停止] 结果: {} | 输出: {}", detail, ShellUtil.abbreviate(out, 500));
        stepDone(task, idx, ok, detail, t);
    }

    private void doStartSteps(DeployTask task, SshSession session, ServerConfig config, DeployTarget target, int idx) {
        long t = System.currentTimeMillis();
        stepStart(task, idx);
        log.info("[启动] 执行启动脚本 target={} jar={} javaCmd={} jvmOpts={} appArgs={}",
                target.getName(), target.jarPath(), target.effectiveJavaCmd(), target.getJvmOpts(), target.getAppArgs());
        CommandResult start = exec(session, config, startScript(target));
        String out = start.getOutput() == null ? "" : start.getOutput();
        // 先以脚本明确标记判断（启动脚本会输出唯一标记 DEPLOY_STARTED_OK / DEPLOY_START_FAILED）
        boolean markedOk = out.contains("DEPLOY_STARTED_OK") && !out.contains("DEPLOY_START_FAILED");
        String pidLine = firstLineWith(out, "DEPLOY_STARTED_OK");
        // 再独立复核进程是否真的存活：用与停止脚本一致的 pid 定位命令单独查询，
        // 避免“脚本标记成功但进程已闪退”或“标记被日志噪音干扰”导致的误判。
        String pid = "";
        boolean probeError = false;
        // 复核最多重试 3 次：JVM 启动 / 重启的瞬间可能抓不到，单次查询容易误判
        for (int attempt = 0; attempt < 3 && pid.isEmpty(); attempt++) {
            try {
                CommandResult probe = exec(session, config, "PID=$(" + pidCommand(target) + "); if [ -n \"$PID\" ]; then echo \"ALIVE $PID\"; else echo NO_PROCESS; fi");
                String po = probe.getOutput() == null ? "" : probe.getOutput();
                probeError = false;
                if (po.contains("ALIVE")) {
                    pid = po.replace("ALIVE", "").trim();
                }
            } catch (Exception e) {
                probeError = true;
                log.warn("[启动] 进程复核失败（第 {} 次）: {}", attempt + 1, e.getMessage());
            }
            if (pid.isEmpty() && attempt < 2) {
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        boolean alive = !pid.isEmpty();
        // 最终成功 = 脚本标记成功 且 进程复核确实存活；复核本身出错（连不上等）时退回脚本标记，
        // 避免「命令都执行不了」被误判成「进程没起来」
        boolean ok = markedOk && (alive || probeError);
        String detail;
        // 只要真的会用到日志文件（命令重定向 / 显式配置了 info 日志）就提示具体路径，
        // 否则说明日志去处由自定义命令自行决定
        boolean hasLog = target.needsLogFile() || target.hasConfiguredInfoLog();
        if (ok) {
            detail = "进程已启动，" + (pidLine.isEmpty() ? "" : pidLine + "，") + "运行 PID=" + pid
                    + (hasLog ? "，日志: " + target.effectiveLogFile() : "（自定义启动命令，日志输出由命令决定）");
        } else if (markedOk && !alive) {
            detail = "脚本回报启动成功，但复核发现进程未存活（可能启动后闪退）。"
                    + (hasLog ? "请检查日志: " + target.effectiveLogFile()
                              : "请检查自定义启动命令自身的输出（命令未重定向到日志文件）");
            if (target.resolvedStartCommand() != null) {
                detail += "；已使用自定义启动命令，请确认命令已后台运行，且最终 java 进程命令行包含 jar 包名称（否则无法识别进程状态）";
            }
        } else {
            detail = "启动失败：" + ShellUtil.abbreviate(out.replace("DEPLOY_START_FAILED", "进程未存活").trim(), 3000);
            if (target.resolvedStartCommand() != null) {
                detail += "（已使用自定义启动命令：请确认命令能后台拉起进程，且 java 进程命令行包含 jar 包名称）";
            }
        }
        log.info("[启动] 结果: {} | 标记成功={} 进程存活={} pid={}", ok ? "成功" : "失败", markedOk, alive, pid);
        stepDone(task, idx, ok, detail, t);
    }

    private void stepStart(DeployTask task, int idx) {
        StepStatus s = task.step(idx);
        s.status = "RUNNING";
        s.progress = 0;
        task.emitStep(s);
    }

    private void stepProgress(DeployTask task, int idx, int pct, long speed, String detail) {
        StepStatus s = task.step(idx);
        s.progress = pct;
        s.speed = speed;
        if (detail != null) {
            s.detail = detail;
        }
        task.emitStep(s);
    }

    private void stepDone(DeployTask task, int idx, boolean ok, String detail, long startTs) {
        StepStatus s = task.step(idx);
        s.status = ok ? "SUCCESS" : "FAIL";
        s.detail = detail;
        s.costMs = System.currentTimeMillis() - startTs;
        s.progress = 100;
        task.emitStep(s);
    }

    private boolean taskAllOk(DeployTask task) {
        for (StepStatus s : task.steps) {
            if (!"SUCCESS".equals(s.status)) {
                return false;
            }
        }
        return true;
    }

    private void finishTask(DeployTask task, ServerConfig config, DeployTarget target, String action, long begin, String message, boolean success) {
        DeployResult result = toResult(task, message, begin);
        operationLogService.record(config.getId(), displayName(config, target), action, success, result.getCostMs(), message);
        // 发布（DEPLOY）成功：记录最近发布时间并持久化，供「服务总体看板」展示
        if ("DEPLOY".equals(action) && success && target != null) {
            try {
                targetStore.markDeployed(target.getId());
            } catch (Exception e) {
                log.warn("记录最近发布时间失败[{}]: {}", target.getId(), e.getMessage());
            }
        }
        task.complete(result);
    }

    private void failTask(DeployTask task, ServerConfig config, DeployTarget target, Exception e) {
        log.error("任务执行失败[{}]: {}", task.action, e.getMessage(), e);
        // 把正在执行的步骤标记为失败，并附上错误信息
        String msg = e.getMessage();
        if (msg != null && msg.toLowerCase().contains("permission denied") && !config.isSuEnabled()) {
            msg = msg + "（登录账号对目标目录无写权限，请在服务器配置中开启「su 切换到 root」后重试）";
        }
        for (StepStatus s : task.steps) {
            if ("RUNNING".equals(s.status)) {
                s.status = "FAIL";
                s.detail = msg;
                s.progress = 100;
            }
        }
        if (!task.steps.isEmpty() && "PENDING".equals(task.steps.get(0).status)) {
            task.steps.get(0).status = "FAIL";
            task.steps.get(0).detail = msg;
        }
        // 构建完整结果并通过 done 事件下发给前端：前端统一用 renderResult 重绘全部步骤，
        // 失败的步骤会显示红色 ✗，不再遗留“执行中/上传中”的转圈状态。
        DeployResult result = toResult(task, msg, task.startTime);
        operationLogService.record(config.getId(), displayName(config, target), task.action, false, result.getCostMs(), msg);
        task.complete(result);
    }

    private DeployResult toResult(DeployTask task, String message, long begin) {
        DeployResult r = new DeployResult();
        boolean ok = taskAllOk(task);
        r.setMessage(message);
        r.setSuccess(ok);
        r.setCostMs(System.currentTimeMillis() - begin);
        for (StepStatus s : task.steps) {
            r.step(s.name, "SUCCESS".equals(s.status), s.detail, s.costMs);
        }
        return r;
    }

    // ---------------------------------------------------------------- 状态 / 日志 / 备份（同步）

    public AppStatus status(String targetId) {
        ServerConfig config = resolveConfig(targetId);
        DeployTarget target = resolveTarget(targetId);
        AppStatus status = baseStatus(config, target);
        SshSession session = null;
        try {
            session = sshService.open(config);
            status.setConnected(true);
            fillRunningStatus(status, target, config, session);
            return status;
        } catch (Exception e) {
            status.setConnected(false);
            status.setRunning(false);
            status.setMessage("连接失败: " + e.getMessage());
            return status;
        } finally {
            closeQuietly(session);
        }
    }

    /**
     * 批量状态：在一台服务器上用<b>一次 SSH 连接</b>顺序查完它下面所有发布配置的运行状态，
     * 供列表卡片左侧的状态点使用（运行中 / 已停止 / 异常）。
     *
     * <p>相比前端逐个调 {@link #status(String)}，8 个配置也只要 1 次登录，
     * 轮询时对服务器几乎无压力。</p>
     *
     * <p>两种情况不返回该配置的状态（前端保留上一次的状态点，不会误报红点）：
     * 前端静态资源配置（没有进程）、开启动态码但当前既无有效动态码也无存活连接。</p>
     */
    public Map<String, AppStatus> statuses(String serverId) {
        Map<String, AppStatus> result = new LinkedHashMap<String, AppStatus>();
        ServerConfig config = store.getForConnect(serverId);
        if (config == null) {
            throw new IllegalArgumentException("服务器不存在");
        }
        List<DeployTarget> list = targetStore.listByServer(serverId);
        if (list == null || list.isEmpty()) {
            return result;
        }
        if (config.isDynamicCodeEnabled() && !dynamicCodeStore.hasValid(config.getId())
                && !sshService.hasLiveConnection(config)) {
            return result;
        }
        SshSession session = null;
        try {
            session = sshService.open(config);
        } catch (Exception e) {
            for (DeployTarget t : list) {
                AppStatus st = baseStatus(config, t);
                st.setConnected(false);
                st.setRunning(false);
                st.setMessage("连接失败: " + e.getMessage());
                result.put(t.getId(), st);
            }
            return result;
        }
        try {
            for (DeployTarget t : list) {
                AppStatus st = baseStatus(config, t);
                st.setConnected(true);
                if ("frontend".equals(t.getType())) {
                    // 前端静态资源没有常驻进程，状态点保持灰点（不参与运行/异常判断）
                    st.setRunning(false);
                    st.setMessage("前端发布（无进程状态）");
                    result.put(t.getId(), st);
                    continue;
                }
                try {
                    fillRunningStatus(st, t, config, session);
                } catch (Exception e) {
                    st.setConnected(false);
                    st.setRunning(false);
                    st.setMessage("查询失败: " + e.getMessage());
                }
                result.put(t.getId(), st);
            }
        } finally {
            closeQuietly(session);
        }
        return result;
    }

    /** 状态对象里那些与 SSH 无关的字段（配置本身的信息），单独出来后单个 / 批量查询共用 */
    private AppStatus baseStatus(ServerConfig config, DeployTarget target) {
        AppStatus status = new AppStatus();
        status.setServerId(config.getId());
        status.setServerName(config.getName());
        status.setTargetId(target.getId());
        status.setTargetName(target.getName());
        status.setJarPath(target.jarPath());
        status.setRemoteDir(target.getRemoteDir());
        status.setStartCommand(target.displayStartCommand());
        status.setLogFile(target.effectiveInfoLogFile());
        status.setErrorLogFile(target.effectiveErrorLogFile());
        return status;
    }

    /** 在已建立的连接上执行探测脚本，填充 PID / 启动时间 / 运行时长 / 内存 / jar 信息 */
    private void fillRunningStatus(AppStatus status, DeployTarget target, ServerConfig config, SshSession session) {
        CommandResult r = exec(session, config, statusScript(target));
        Map<String, String> kv = parseKv(r.getOutput());
        String pid = kv.get("PID");
        status.setRunning(ShellUtil.isNotBlank(pid));
        status.setPid(pid);
        status.setPids(kv.get("PIDS"));
        status.setStartTime(kv.get("START"));
        status.setUptime(kv.get("UPTIME"));
        String rss = kv.get("RSS");
        if (ShellUtil.isNotBlank(rss)) {
            try {
                status.setMemory(readableSize(Long.parseLong(rss.trim()) * 1024L));
            } catch (NumberFormatException ignored) {
                status.setMemory(rss);
            }
        }
        status.setJarInfo(kv.get("JAR"));
        status.setMessage(status.isRunning() ? "运行中" : "未运行");
    }

    /**
     * 服务器内存使用情况（单位 MB），供看板显示「已用 / 剩余」。
     * <p>读 {@code /proc/meminfo}：total = MemTotal，可用 = MemAvailable（老内核没有该字段时退回
     * MemFree + Buffers + Cached），used = total - 可用。用普通登录账号执行，不需要 su 提权。
     */
    public Map<String, Object> serverMemory(String serverId) {
        ServerConfig config = store.getForConnect(serverId);
        if (config == null) {
            throw new IllegalArgumentException("服务器不存在");
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("serverId", serverId);
        SshSession session = null;
        try {
            session = sshService.open(config);
            CommandResult r = session.exec(
                    "cat /proc/meminfo 2>/dev/null | grep -E '^(MemTotal|MemFree|MemAvailable|Buffers|Cached):'");
            data.putAll(parseMeminfo(r.getOutput()));
            return data;
        } catch (Exception e) {
            data.put("ok", false);
            data.put("message", e.getMessage());
            return data;
        } finally {
            closeQuietly(session);
        }
    }

    /** 解析 `/proc/meminfo`（只看 MemTotal / MemFree / MemAvailable / Buffers / Cached），返回 MB 与使用率 */
    static Map<String, Object> parseMeminfo(String meminfo) {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        long totalKb = 0L;
        long availKb = -1L;
        long freeKb = 0L;
        long buffersKb = 0L;
        long cachedKb = 0L;
        for (String line : (meminfo == null ? "" : meminfo).split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String[] parts = line.substring(colon + 1).trim().split("\\s+");
            long kb;
            try {
                kb = Long.parseLong(parts[0]);
            } catch (Exception ignore) {
                continue;
            }
            if ("MemTotal".equals(key)) {
                totalKb = kb;
            } else if ("MemAvailable".equals(key)) {
                availKb = kb;
            } else if ("MemFree".equals(key)) {
                freeKb = kb;
            } else if ("Buffers".equals(key)) {
                buffersKb = kb;
            } else if ("Cached".equals(key)) {
                cachedKb = kb;
            }
        }
        if (totalKb <= 0) {
            data.put("ok", false);
            data.put("message", "无法读取 /proc/meminfo（该服务器可能不是 Linux）");
            return data;
        }
        long available = availKb >= 0 ? availKb : (freeKb + buffersKb + cachedKb);
        long usedKb = Math.max(0L, totalKb - available);
        data.put("ok", true);
        data.put("totalMb", totalKb / 1024);
        data.put("usedMb", usedKb / 1024);
        data.put("freeMb", available / 1024);
        data.put("usedPercent", Math.round(usedKb * 1000.0 / totalKb) / 10.0);
        return data;
    }

    /** 关键词检索时最多扫描的日志尾部字节数（避免超大日志全量 grep 卡住） */
    private static final long LOG_SEARCH_MAX_BYTES = 20L * 1024 * 1024;

    /**
     * 查看运行日志。
     *
     * @param type info / error，默认 info
     * @param q    关键词，可为空；多个关键词用空格分隔（AND，需同时命中），含空格的关键词用双引号包裹，
     *             如 {@code ERROR "2026-11-25 17:30"}
     */
    public String tailLog(String targetId, String type, int lines, String q) {
        int n = lines <= 0 ? 200 : Math.min(lines, 2000);
        ServerConfig config = resolveConfig(targetId);
        DeployTarget target = resolveTarget(targetId);
        boolean errorLog = "error".equalsIgnoreCase(type == null ? "" : type.trim());
        String path = target.logFileOf(type);
        // 不再因为「自定义启动命令未引用日志」就直接拒绝读取：
        // 日志可能由应用日志框架（logback 等）写入固定路径，只要文件在就照常读；
        // 文件不存在时再在提示里说明可能的原因。
        List<String> keywords = splitKeywords(q);
        SshSession session = null;
        try {
            session = sshService.open(config);
            StringBuilder script = new StringBuilder();
            script.append("if [ ! -f ").append(ShellUtil.quote(path)).append(" ]; then echo ")
                    .append(ShellUtil.quote("日志文件不存在: " + path)).append("; exit 0; fi\n");
            if (keywords.isEmpty()) {
                script.append("tail -n ").append(n).append(' ').append(ShellUtil.quote(path));
            } else {
                // 先截取日志尾部一段，再逐关键词 grep（链式管道 = AND），最后取最新 n 行
                script.append("tail -c ").append(LOG_SEARCH_MAX_BYTES).append(' ').append(ShellUtil.quote(path));
                for (String kw : keywords) {
                    script.append(" | grep -i -F -e ").append(ShellUtil.quote(kw));
                }
                script.append(" | tail -n ").append(n);
            }
            CommandResult r = exec(session, config, script.toString());
            String out = r.getOutput() == null ? "" : r.getOutput();
            String trimmed = out.trim();
            // 文件不存在：说明日志文件路径，并按当前配置补充可能的原因
            if (trimmed.startsWith("日志文件不存在")) {
                StringBuilder msg = new StringBuilder(trimmed);
                if (errorLog) {
                    msg.append("\n请确认日志框架已把 error 日志写入该路径，或在发布配置里修改「error 日志文件」。");
                } else if (!target.needsLogFile()) {
                    msg.append("\n当前配置使用自定义启动命令，且命令未把输出重定向到日志文件；")
                            .append("如果日志由应用日志框架（logback 等）写入，请确认发布配置里的「info 日志文件」路径正确：")
                            .append(target.effectiveInfoLogFile());
                }
                return msg.toString();
            }
            if (keywords.isEmpty()) {
                return out;
            }
            if (trimmed.isEmpty()) {
                return "未找到匹配内容（关键词：" + joinKeywords(keywords) + "）。\n可尝试减少关键词或调整行数。";
            }
            return out;
        } finally {
            closeQuietly(session);
        }
    }

    /**
     * 拆分日志检索关键词：空格分隔多个条件（AND），双引号 / 单引号包裹的内容作为一个整体，
     * 例如 {@code ERROR "2026-11-25 17:30"} → [ERROR, 2026-11-25 17:30]。
     */
    private static List<String> splitKeywords(String q) {
        List<String> list = new ArrayList<String>();
        if (ShellUtil.isBlank(q)) {
            return list;
        }
        Matcher m = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)").matcher(q.trim());
        while (m.find()) {
            String token = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
            if (token != null && !token.trim().isEmpty() && list.size() < 10) {
                list.add(token.trim());
            }
        }
        return list;
    }

    private static String joinKeywords(List<String> keywords) {
        StringBuilder sb = new StringBuilder();
        for (String k : keywords) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(k.contains(" ") ? "\"" + k + "\"" : k);
        }
        return sb.toString();
    }

    /** 需要提前创建的日志目录（info 日志；显式配置的 error 日志），返回已带前导空格的 shell 片段 */
    private String logDirMk(DeployTarget t) {
        StringBuilder sb = new StringBuilder();
        if (t.needsLogFile()) {
            String p = parentDir(t.effectiveInfoLogFile());
            if (ShellUtil.isNotBlank(p)) {
                sb.append(' ').append(ShellUtil.quote(p));
            }
        }
        if (t.hasConfiguredErrorLog()) {
            String p = parentDir(t.effectiveErrorLogFile());
            if (ShellUtil.isNotBlank(p) && sb.indexOf(ShellUtil.quote(p)) < 0) {
                sb.append(' ').append(ShellUtil.quote(p));
            }
        }
        return sb.toString();
    }

    public List<Map<String, String>> listBackups(String targetId) {
        ServerConfig config = resolveConfig(targetId);
        DeployTarget target = resolveTarget(targetId);
        // 备份可能在「配置的备份目录」和「jar 包目录 / 发布目录」两处，按文件名去重（先出现的位置优先）
        Map<String, Map<String, String>> dedup = new LinkedHashMap<String, Map<String, String>>();
        SshSession session = null;
        try {
            session = sshService.open(config);
            CommandResult r = exec(session, config, listBackupScript(target));
            String[] lines = r.getOutput().split("\n");
            for (String line : lines) {
                String s = line.trim();
                if (s.length() == 0 || !s.contains("|")) {
                    continue;
                }
                String[] parts = s.split("\\|", -1);
                if (dedup.containsKey(parts[0])) {
                    continue;
                }
                Map<String, String> item = new LinkedHashMap<String, String>();
                item.put("name", parts[0]);
                item.put("size", parts.length > 1 ? parts[1] : "");
                item.put("time", parts.length > 2 ? parts[2] : "");
                dedup.put(parts[0], item);
            }
            List<Map<String, String>> flat = new ArrayList<Map<String, String>>(dedup.values());
            // 后端：同一次发布上传的多个 jar 共用同一个时间戳，聚合成一条「历史版本」，
            // 前端一列看到的是「N 个 jar：a.jar、b.jar」，回退时整组还原
            return "frontend".equals(target.getType()) ? flat : groupJarBackups(flat);
        } finally {
            closeQuietly(session);
        }
    }

    /** 备份文件名里的版本时间戳：<jar名>.<yyyyMMddHHmmss> */
    private static final Pattern BACKUP_TS = Pattern.compile("^(.*)\\.([0-9]{14})$");

    /** 备份文件名对应的版本时间戳；不是这个格式返回 null */
    private static String versionStampOf(String backupName) {
        if (backupName == null) {
            return null;
        }
        Matcher m = BACKUP_TS.matcher(backupName.trim());
        return m.matches() ? m.group(2) : null;
    }

    /** 把「<jar名>.<时间戳>」列表按时间戳聚合成历史版本（顺序按首次出现，即最新在前） */
    private static List<Map<String, String>> groupJarBackups(List<Map<String, String>> flat) {
        LinkedHashMap<String, List<Map<String, String>>> byTs = new LinkedHashMap<String, List<Map<String, String>>>();
        for (Map<String, String> it : flat) {
            String name = it.get("name");
            Matcher m = BACKUP_TS.matcher(name == null ? "" : name);
            String key = m.matches() ? m.group(2) : (name == null ? "" : name);
            List<Map<String, String>> items = byTs.get(key);
            if (items == null) {
                items = new ArrayList<Map<String, String>>();
                byTs.put(key, items);
            }
            items.add(it);
        }
        List<Map<String, String>> out = new ArrayList<Map<String, String>>();
        for (Map.Entry<String, List<Map<String, String>>> e : byTs.entrySet()) {
            List<Map<String, String>> items = e.getValue();
            long bytes = 0L;
            List<String> jars = new ArrayList<String>();
            for (Map<String, String> it : items) {
                try {
                    bytes += Long.parseLong(it.get("size") == null ? "0" : it.get("size").trim());
                } catch (NumberFormatException ignore) {
                    // 老版本给的是 du -h 的字符串，忽略即可
                }
                Matcher m = BACKUP_TS.matcher(it.get("name") == null ? "" : it.get("name"));
                jars.add(m.matches() ? m.group(1) : it.get("name"));
            }
            String firstName = items.get(0).get("name");
            Map<String, String> row = new LinkedHashMap<String, String>();
            // name 保持真实文件名：回滚接口按它对上版本时间戳
            row.put("name", firstName);
            row.put("size", readableSize(bytes));
            row.put("time", items.get(0).get("time"));
            row.put("version", e.getKey());
            row.put("count", String.valueOf(items.size()));
            row.put("jars", joinNames(jars));
            row.put("display", items.size() == 1 ? firstName
                    : (items.size() + " 个 jar：" + joinNames(jars)));
            out.add(row);
        }
        return out;
    }

    private static String joinNames(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(n);
        }
        return sb.toString();
    }

    /** 连接测试：验证账号密码是否可用，并查看远端 java 版本（服务器级） */
    public Map<String, Object> testConnection(String serverId) {
        long begin = System.currentTimeMillis();
        ServerConfig config = store.getForConnect(serverId);
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        SshSession session = null;
        try {
            session = sshService.open(config);
            CommandResult who = session.exec("echo CONNECT_OK; whoami; pwd");
            CommandResult java = exec(session, config, "java -version 2>&1 | head -3");
            map.put("success", Boolean.TRUE);
            map.put("login", who.getOutput());
            map.put("java", java.getOutput());
            map.put("remoteDir", "（发布目录请在各发布配置中维护）");
            if (config.isSuEnabled()) {
                CommandResult suWho = exec(session, config, "echo SU_OK; whoami");
                boolean suOk = suWho.isSuccess() && suWho.getOutput().contains("SU_OK");
                map.put("suEnabled", Boolean.TRUE);
                map.put("suUser", config.effectiveSuUser());
                map.put("su", (suOk ? "su 切换成功，当前身份: " : "su 切换失败: ") + suWho.getOutput());
            }
            operationLogService.record(config, "TEST", true, System.currentTimeMillis() - begin, "连接成功");
            return map;
        } catch (DynamicCodeRequiredException e) {
            // 交给前端弹窗输入动态码后重试，不当作「测试失败」返回
            throw e;
        } catch (Exception e) {
            map.put("success", Boolean.FALSE);
            map.put("message", e.getMessage());
            operationLogService.record(config, "TEST", false, System.currentTimeMillis() - begin, e.getMessage());
            return map;
        } finally {
            closeQuietly(session);
        }
    }

    // ---------------------------------------------------------------- 解析辅助

    /** 按发布配置 id 解析：返回其所属服务器（连接凭据已解密） */
    public ServerConfig resolveConfig(String targetId) {
        DeployTarget target = targetStore.get(targetId);
        if (target == null) {
            throw new IllegalArgumentException("发布配置不存在");
        }
        ServerConfig config = store.getForConnect(target.getServerId());
        requireDynamicCode(config);
        return config;
    }

    /**
     * 开启动态码的服务器：只有「真的要新建连接」时才要求输入动态码。
     *
     * <p>满足以下任一条件即放行：已经有有效动态码；连接池里已有可复用的存活连接（不会重新认证）。</p>
     *
     * <p>放在接口线程里（建任务之前）检查，前端拿到的就是 428 而不是「任务已创建、执行时才失败」，
     * 这样才能在真正连接前弹窗要求输入动态码。后台任务线程里不会走到这里。</p>
     */
    private void requireDynamicCode(ServerConfig config) {
        if (!config.isDynamicCodeEnabled()) {
            return;
        }
        if (dynamicCodeStore.hasValid(config.getId())) {
            return;
        }
        // 连接池里还有可用连接（一直在操作、没有被空闲回收）时，本次操作直接复用，不会重新认证，
        // 因此不需要动态码。否则会出现「明明还连着，只是动态码缓存过了 5 分钟就弹窗要码」的打扰。
        if (sshService.hasLiveConnection(config)) {
            return;
        }
        throw new DynamicCodeRequiredException(config.getId(), config.getName());
    }

    public DeployTarget resolveTarget(String targetId) {
        DeployTarget target = targetStore.get(targetId);
        if (target == null) {
            throw new IllegalArgumentException("发布配置不存在");
        }
        String name = target.getName() == null ? targetId : target.getName();
        if ("frontend".equals(target.getType())) {
            // 前端静态资源：只要求发布目录；本机发布路径可留空（改用手动上传压缩包）
            if (ShellUtil.isBlank(target.getRemoteDir())) {
                throw new IllegalArgumentException("发布配置「" + name + "」尚未填写发布目录，请先编辑发布配置");
            }
        } else if (target.isCustomDeploy()) {
            // 自定义部署：jar 名称由上传的文件自动识别，首次上传前允许为空，因此这里只校验收 jar 包目录
            if (ShellUtil.isBlank(target.getRemoteDir())) {
                throw new IllegalArgumentException("发布配置「" + name + "」尚未填写 jar 包目录，请先编辑发布配置");
            }
        } else if (ShellUtil.isBlank(target.getRemoteDir()) || ShellUtil.isBlank(target.getJarName())) {
            throw new IllegalArgumentException("发布配置「" + name
                    + "」尚未填写 jar 包目录与 jar 名称，请先编辑发布配置");
        }
        return target;
    }

    private static String displayName(ServerConfig config, DeployTarget target) {
        String server = config == null ? "" : config.getName();
        String tname = target == null ? "" : target.getName();
        if (ShellUtil.isNotBlank(server) && ShellUtil.isNotBlank(tname)) {
            return server + " / " + tname;
        }
        return ShellUtil.isNotBlank(server) ? server : tname;
    }

    // ---------------------------------------------------------------- 任务创建

    /**
     * 在共享 taskMap 中登记一个服务器级任务（JDK 安装等不绑定发布配置的操作复用此能力），
     * 使其可被 {@code /api/deploy/tasks/{taskId}/stream} 的 SSE 端点正常订阅进度。
     */
    public DeployTask createServerTask(ServerConfig config, String action) {
        DeployTask t = new DeployTask();
        t.taskId = UUID.randomUUID().toString().replace("-", "");
        t.serverId = config.getId();
        t.serverName = config.getName();
        t.action = action;
        t.startTime = System.currentTimeMillis();
        taskMap.put(t.taskId, t);
        lastTaskByTarget.put(config.getId(), t.taskId);
        return t;
    }

    /**
     * 登记一个集群级任务（如 Nacos 集群部署跨多台服务器），
     * serverId/serverName 仅用于展示与 lastTaskByTarget 索引，使其可被 SSE 端点正常订阅进度。
     */
    public DeployTask createClusterTask(String action, String title) {
        DeployTask t = new DeployTask();
        t.taskId = UUID.randomUUID().toString().replace("-", "");
        t.serverId = title;
        t.serverName = title;
        t.action = action;
        t.startTime = System.currentTimeMillis();
        taskMap.put(t.taskId, t);
        lastTaskByTarget.put(title, t.taskId);
        return t;
    }

    private synchronized DeployTask createTask(ServerConfig config, DeployTarget target, String action) {
        // 同一发布配置同时只允许一个任务：连点「一键发布」会让两个任务交叉执行
        // （A 刚启动、B 又把它停掉），两套配置之间不受影响，但同一个配置内必须串行
        String running = runningAction(target.getId());
        if (running != null) {
            throw new IllegalStateException("该发布配置正在执行「" + running + "」，请等待当前任务结束后再操作");
        }
        DeployTask t = new DeployTask();
        t.taskId = UUID.randomUUID().toString().replace("-", "");
        t.serverId = config.getId();
        t.serverName = displayName(config, target);
        t.action = action;
        t.startTime = System.currentTimeMillis();
        taskMap.put(t.taskId, t);
        lastTaskByTarget.put(target.getId(), t.taskId);
        return t;
    }

    /** 该发布配置是否有尚未结束的任务；有则返回其动作名，否则返回 null */
    private String runningAction(String targetId) {
        String lastId = lastTaskByTarget.get(targetId);
        if (lastId == null) {
            return null;
        }
        DeployTask last = taskMap.get(lastId);
        return last != null && !last.isFinished() ? last.action : null;
    }

    // ---------------------------------------------------------------- 远程脚本

    private String startScript(DeployTarget t) {
        List<String> names = t.effectiveJarNames();
        // 填写了「自定义启动命令」时，用它完全覆盖默认启动脚本：
        // 不再自动 cd 到 jar 目录、不再校验 jar 是否存在（命令可能压根不用 jar，例如 systemctl / 启动脚本）
        String custom = t.resolvedStartCommand();
        boolean useCustom = custom != null;
        String pidFile = ShellUtil.quote(t.effectivePidFile());
        int waitSeconds = Math.max(1, properties.getStartWaitSeconds());
        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n");
        // 只有确实会写日志文件时才建日志目录：自定义启动命令不再默认重定向到日志文件，
        // 若无日志占位符 / 日志路径引用，就不该凭空创建 logs 目录
        String md = logDirMk(t);
        if (!md.isEmpty()) {
            sb.append("mkdir -p").append(md).append("\n");
        }
        if (!useCustom) {
            sb.append("cd ").append(ShellUtil.quote(t.getRemoteDir())).append("\n");
            if (names.isEmpty()) {
                sb.append("echo 'START_FAILED 尚未上传 jar 包（jar 名称由上传文件自动识别），请先上传后再启动'; exit 1\n");
            } else {
                for (String n : names) {
                    sb.append("if [ ! -f ").append(ShellUtil.quote(t.jarPath(n))).append(" ]; then echo 'START_FAILED jar 不存在: ")
                            .append(t.jarPath(n)).append("'; exit 1; fi\n");
                }
            }
        }
        // 自定义命令与后续步骤不使用 set -e，避免 source /etc/profile 返回非 0 时中断启动
        sb.append("set +e\n");
        if (ShellUtil.isNotBlank(t.getPreStartCmd())) {
            sb.append(t.getPreStartCmd().trim()).append("\n");
        }
        if (useCustom) {
            // 自定义启动命令：占位符已替换，按原样执行（不附加 cd，工作目录为登录用户家目录）
            sb.append(custom.trim()).append("\n");
            sb.append(pollPidScript(t, waitSeconds));
            sb.append("if [ -z \"$PID\" ]; then echo 'DEPLOY_START_FAILED 进程未存活'; exit 1; fi\n");
            // 自定义命令不保证是后台操作，$! 不可靠，直接写复核到的真实 PID 供停止脚本使用
            sb.append("echo \"$PID\" > ").append(pidFile).append("\n");
        } else {
            String jar = ShellUtil.quote(t.jarPath());
            sb.append("nohup ").append(ShellUtil.quote(t.effectiveJavaCmd())).append(' ')
                    .append(ShellUtil.trimToEmpty(t.getJvmOpts())).append(" -jar ").append(jar).append(' ')
                    .append(ShellUtil.trimToEmpty(t.getAppArgs()))
                    .append(" >> ").append(ShellUtil.quote(t.effectiveInfoLogFile())).append(" 2>&1 &\n");
            sb.append("echo $! > ").append(pidFile).append("\n");
            sb.append(pollPidScript(t, waitSeconds));
            // 用唯一且稳定的标记表达启动结果，避免应用自身日志里的 FAIL/ERROR 字样被误判为启动失败。
            // 标记单独成行、前缀固定，便于前端/后端精确匹配，不混入应用日志尾部内容。
            sb.append("if [ -z \"$PID\" ]; then echo 'DEPLOY_START_FAILED 进程未存活'; exit 1; fi\n");
        }
        sb.append("echo \"DEPLOY_STARTED_OK pid=$PID\"\n");
        if (ShellUtil.isNotBlank(t.getPostStartCmd())) {
            sb.append(t.getPostStartCmd().trim()).append("\n");
        }
        return sb.toString();
    }

    /**
     * 启动后轮询进程是否出现：每秒查一次、最多等 {@code seconds} 秒。
     * 原来只 sleep 一次再查，应用启动稍慢（或自定义脚本里再起一层）就误判「启动失败」。
     * 结果写入 shell 变量 PID（空 = 未找到）。
     */
    private String pollPidScript(DeployTarget t, int seconds) {
        StringBuilder sb = new StringBuilder();
        sb.append("PID=''\ni=0\n");
        sb.append("while [ $i -lt ").append(seconds).append(" ]; do\n");
        sb.append("  PID=$(").append(pidCommand(t)).append(")\n");
        sb.append("  [ -n \"$PID\" ] && break\n");
        sb.append("  sleep 1\n");
        sb.append("  i=$((i+1))\n");
        sb.append("done\n");
        return sb.toString();
    }

    private String stopScript(DeployTarget t) {
        int wait = Math.max(3, properties.getStopWaitSeconds());
        String pidFile = ShellUtil.quote(t.effectivePidFile());
        String nameRe = ShellUtil.quote(jarRegex(t, false));
        StringBuilder sb = new StringBuilder();
        // 先按发布目录精确定位，再与 pid 文件合并去重：
        // 同机同账号下可能有生产/测试两套同名 jar，只按文件名杀会把两套一起干掉
        sb.append("PIDS=$(").append(pidListCommand(t)).append(")\n");
        sb.append("PF=").append(pidFile).append("\n");
        sb.append("if [ -f \"$PF\" ]; then FP=$(cat \"$PF\" 2>/dev/null | tr -d ' \\t\\r\\n' | head -1); ");
        sb.append("if [ -n \"$FP\" ] && kill -0 \"$FP\" 2>/dev/null; then ");
        sb.append("case \" $PIDS \" in *\" $FP \"*) ;; *) ");
        // pid 文件可能与实际不符（进程重启后残留），只有定位不到进程、
        // 或该 PID 的命令行确实含本配置的 jar 名时才纳入，避免误杀无关进程
        sb.append("if [ -z \"$PIDS\" ]; then PIDS=\"$FP\"; ");
        sb.append("elif ps -o args= -p $FP 2>/dev/null | grep -qE ").append(nameRe);
        sb.append("; then PIDS=\"$PIDS $FP\"; fi ;; esac; fi; fi\n");
        sb.append("PIDS=$(echo $PIDS)\n");
        sb.append("if [ -z \"$PIDS\" ]; then echo 'NOT_RUNNING 没有正在运行的进程'; rm -f \"$PF\"; exit 0; fi\n");
        sb.append("echo \"停止进程 pid=$PIDS\"\n");
        sb.append("kill $PIDS 2>/dev/null\n");
        // 等待优雅退出
        sb.append("i=0\n");
        sb.append("while [ $i -lt ").append(wait).append(" ]; do\n");
        sb.append("  LEFT=''\n");
        sb.append("  for q in $PIDS; do kill -0 \"$q\" 2>/dev/null && LEFT=\"$LEFT $q\"; done\n");
        sb.append("  if [ -z \"$(echo $LEFT)\" ]; then echo STOPPED; rm -f \"$PF\"; exit 0; fi\n");
        sb.append("  sleep 1\n");
        sb.append("  i=$((i+1))\n");
        sb.append("done\n");
        // 优雅退出超时：只强杀本次定位到的 PID，不用 pkill -f，避免连同名 jar 的其它环境一起杀掉
        sb.append("echo '优雅停止超时，强制结束'\n");
        sb.append("kill -9 $LEFT 2>/dev/null\n");
        sb.append("sleep 1\n");
        sb.append("LEFT=''\n");
        sb.append("for q in $PIDS; do kill -0 \"$q\" 2>/dev/null && LEFT=\"$LEFT $q\"; done\n");
        sb.append("if [ -n \"$(echo $LEFT)\" ]; then echo KILL_FAILED; rm -f \"$PF\"; exit 1; fi\n");
        sb.append("rm -f \"$PF\"\n");
        sb.append("echo FORCE_KILLED\n");
        return sb.toString();
    }

    private String statusScript(DeployTarget t) {
        StringBuilder sb = new StringBuilder();
        // 先按发布目录精确定位真实进程（最准确）；定位不到再回退启动时写入的 pid 文件。
        // 多 jar 时只看「主 jar 包」（未配置则任一 jar 命中即算运行），避免把同目录另一个 jar 的进程当主服务。
        List<String> mon = t.monitorJarNames();
        boolean needAll = mon.size() < jarNamesOf(t).size();
        sb.append("MPIDS=$(").append(pidListCommand(t, mon)).append(")\n");
        sb.append("PID=$(echo $MPIDS | awk '{print $1}')\n");
        if (needAll) {
            // 额外统计全部 jar 的进程，供页面显示「共 N 个进程」
            sb.append("APIDS=$(").append(pidListCommand(t)).append(")\n");
        } else {
            sb.append("APIDS=\"$MPIDS\"\n");
        }
        sb.append("PF=").append(ShellUtil.quote(t.effectivePidFile())).append("\n");
        sb.append("if [ -z \"$PID\" ] && [ -f \"$PF\" ]; then P=$(cat \"$PF\" 2>/dev/null | tr -d ' \\t\\r\\n' | head -1); ");
        sb.append("if [ -n \"$P\" ] && kill -0 \"$P\" 2>/dev/null; then PID=\"$P\"; fi; fi\n");
        sb.append("[ -z \"$(echo $APIDS)\" ] && APIDS=\"$PID\"\n");
        sb.append("echo \"PIDS|$(echo $APIDS)\"\n");
        sb.append("echo \"PID|$PID\"\n");
        sb.append("if [ -n \"$PID\" ]; then\n");
        // 启动时间统一输出 YYYY-MM-DD HH:mm:ss：
        // 优先取 /proc/<pid> 的修改时间（即进程创建时间），避免 ps lstart 的英文/本地化格式（Wed Nov 25 16:12:07 2026）；
        // date -r 不可用时退回 stat -c %y，最后才回退 ps lstart（由前端兜底格式化）。
        sb.append("  ST=$(date -r /proc/$PID '+%Y-%m-%d %H:%M:%S' 2>/dev/null)\n");
        sb.append("  [ -z \"$ST\" ] && ST=$(stat -c '%y' /proc/$PID 2>/dev/null | cut -d. -f1)\n");
        sb.append("  [ -z \"$ST\" ] && ST=$(ps -o lstart= -p $PID 2>/dev/null | sed 's/^ *//')\n");
        sb.append("  echo \"START|$ST\"\n");
        sb.append("  echo \"UPTIME|$(ps -o etime= -p $PID 2>/dev/null | tr -d ' ')\"\n");
        sb.append("  echo \"RSS|$(ps -o rss= -p $PID 2>/dev/null | tr -d ' ')\"\n");
        sb.append("fi\n");
        // jar 信息：自定义部署可能包含多个 jar，逐个取大小与时间后拼成一行；主 jar 前加 ★ 标记
        sb.append("JI=''\n");
        for (String n : jarNamesOf(t)) {
            if (ShellUtil.isBlank(n)) {
                continue;
            }
            sb.append("JI=\"$JI ").append(isPrimaryJar(t, n) ? "★" : "").append(n)
                    .append(": $(ls -lh ").append(ShellUtil.quote(t.jarPath(n)))
                    .append(" 2>/dev/null | awk '{print $5\" \"$6\" \"$7\" \"$8}')\"\n");
        }
        sb.append("echo \"JAR|$JI\"\n");
        return sb.toString();
    }

    /** 该 jar 是否为「状态查询用的主 jar」（未配置主 jar 时恒 false），仅用于状态信息里加标记 */
    private static boolean isPrimaryJar(DeployTarget t, String name) {
        if (ShellUtil.isBlank(t.getPrimaryJar()) || ShellUtil.isBlank(name)) {
            return false;
        }
        String p = t.getPrimaryJar().trim();
        int slash = p.lastIndexOf('/');
        if (slash >= 0) {
            p = p.substring(slash + 1).trim();
        }
        return p.equalsIgnoreCase(name.trim());
    }

    /**
     * 发布前备份（后端）：旧 jar 与 conf 目录下的配置文件各留一份带时间戳的副本。
     * <ul>
     *   <li>未配置备份目录：jar 备份在 jar 包目录本身、conf 备份在 conf 目录本身（就地备份同名文件）；</li>
     *   <li>配置了备份目录：两者都备份到该目录；</li>
     *   <li>配置了但目录不存在 / 不可写：自动回退到 jar 包目录（上传目录）备份，不因此中断发布。</li>
     * </ul>
     * 备份文件名为 {@code <原文件名>.<yyyyMMddHHmmss>}，回滚时按 jar 名前缀匹配。
     */
    private String backupScript(DeployTarget t) {
        return backupScript(t, t == null ? null : t.deployFolderName(), null);
    }

    /**
     * 同 {@link #backupScript(DeployTarget)}，但由调用方指定前端部署子目录名
     * （手动上传压缩包时子目录可能来自压缩包文件名，配置里还没记录）。
     */
    private String backupScript(DeployTarget t, String folder) {
        return backupScript(t, folder, null);
    }

    /**
     * 发布前备份（后端）：只备份<b>本配置的</b> jar（配置里登记过的 + 本次要上传的），
     * 不做整目录通配 —— 目录里可能有 agent / 插件等第三方 jar，不该混进历史版本。
     *
     * @param extraNames 本次上传的 jar 名（可为空）；与配置里登记的取并集，
     *                   这样「换包名发布」时旧 jar 也能被备份到
     */
    private String backupScript(DeployTarget t, String folder, List<String> extraNames) {
        if ("frontend".equals(t.getType())) {
            return frontendBackupScript(t, folder);
        }
        String confDir = trimSlash(t.effectiveConfDir());
        boolean configured = t.hasConfiguredBackupDir();

        StringBuilder sb = new StringBuilder();
        sb.append("TS=$(date +%Y%m%d%H%M%S)\n");
        sb.append(backupDirSetup(t));
        // 配置了备份目录 → conf 也集中放这里（含回退后的 jar 包目录）；未配置 → conf 就地在 conf 目录备份
        if (configured) {
            sb.append("CBD=\"$BD\"\n");
        } else {
            sb.append("CBD=").append(ShellUtil.quote(confDir)).append("\n");
        }

        // 1) 备份旧 jar：配置登记过的 + 本次上传的（并集），逐个按名字备份
        List<String> names = new ArrayList<String>();
        for (String n : jarNamesOf(t)) {
            if (ShellUtil.isNotBlank(n) && !names.contains(n.trim())) {
                names.add(n.trim());
            }
        }
        if (extraNames != null) {
            for (String n : extraNames) {
                if (ShellUtil.isNotBlank(n) && !names.contains(n.trim())) {
                    names.add(n.trim());
                }
            }
        }
        sb.append("CNT=0\n");
        for (String n : names) {
            sb.append("if [ -f ").append(ShellUtil.quote(t.jarPath(n))).append(" ]; then\n");
            sb.append("  cp -p ").append(ShellUtil.quote(t.jarPath(n)))
                    .append(" \"$BD/").append(dq(n)).append(".$TS\"")
                    .append(" && { echo \"已备份为 ").append(dq(n)).append(".$TS\"; CNT=$((CNT+1)); }\n");
            sb.append("fi\n");
        }
        sb.append("if [ $CNT -eq 0 ]; then echo '远程暂无旧版本 jar，跳过 jar 备份'; fi\n");

        // 2) 备份 conf 目录里的配置文件（跳过 jar 与已带时间戳的历史备份，避免备份套备份）
        sb.append("CCNT=0\n");
        sb.append("CONF=").append(ShellUtil.quote(confDir)).append("\n");
        sb.append("if [ -d \"$CONF\" ]; then\n");
        sb.append("  for f in \"$CONF\"/*; do\n");
        sb.append("    [ -f \"$f\" ] || continue\n");
        sb.append("    case \"$f\" in *.jar) continue;; esac\n");
        sb.append("    b=$(basename \"$f\")\n");
        sb.append("    case \"$b\" in *.[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) continue;; esac\n");
        sb.append("    cp -p \"$f\" \"$CBD/$b.$TS\" 2>/dev/null && { echo \"已备份配置文件 $b.$TS\"; CCNT=$((CCNT+1)); }\n");
        sb.append("  done\n");
        sb.append("fi\n");
        sb.append("if [ $CCNT -eq 0 ]; then echo 'conf 目录暂无可备份的配置文件'; fi\n");
        sb.append("echo \"备份存放目录: $BD\"\n");
        return sb.toString();
    }

    /**
     * 备份根目录的 shell 初始化：{@code BD=} 配置的备份目录（未配置即 jar 包目录）；
     * 配置了但不可写时回退到 jar 包目录，备份步骤不因此失败。
     */
    private static String backupDirSetup(DeployTarget t) {
        String remoteDir = trimSlash(t.getRemoteDir());
        boolean configured = t.hasConfiguredBackupDir();
        StringBuilder sb = new StringBuilder();
        sb.append("BD=").append(ShellUtil.quote(configured ? trimSlash(t.getBackupDir()) : remoteDir)).append("\n");
        if (configured) {
            sb.append("if ! mkdir -p \"$BD\" 2>/dev/null || [ ! -w \"$BD\" ]; then\n");
            sb.append("  echo \"备份目录不可用：$BD，改为在 jar 包目录备份\"\n");
            sb.append("  BD=").append(ShellUtil.quote(remoteDir)).append("\n");
            sb.append("  mkdir -p \"$BD\" 2>/dev/null\n");
            sb.append("fi\n");
        } else {
            sb.append("mkdir -p \"$BD\" 2>/dev/null\n");
        }
        return sb.toString();
    }

    /**
     * 记录「本版本」备份：把本次上传的 jar 复制一份到备份目录，命名 {@code <jar名>.<TS>}
     * （与旧版本备份同一套规则）。这样历史版本里能直接看到本次发布的包，
     * 回退时按同一 TS 整组还原这几个 jar，而不是只能回到「上一个版本」。
     */
    private String versionSnapshotScript(DeployTarget t, List<String> names) {
        if (names == null || names.isEmpty()) {
            return "echo 'SKIP_SNAPSHOT'\n";
        }
        StringBuilder sb = new StringBuilder();
        // 时间戳往后挪 1 秒：发布前备份与本版本记录常常落在同一秒（小 jar 传得快），
        // 撞上就会把刚备份的旧版本文件覆盖成本版本，必须错开
        sb.append("TS=$(date -d '+1 second' +%Y%m%d%H%M%S 2>/dev/null || date +%Y%m%d%H%M%S)\n");
        sb.append(backupDirSetup(t));
        sb.append("DIR=").append(ShellUtil.quote(trimSlash(t.getRemoteDir()))).append("\n");
        sb.append("CNT=0\n");
        for (String n : names) {
            if (ShellUtil.isBlank(n)) {
                continue;
            }
            String name = dq(n);
            sb.append("if [ -f \"$DIR/").append(name).append("\" ]; then\n");
            sb.append("  cp -p \"$DIR/").append(name).append("\" \"$BD/").append(name).append(".$TS\"")
                    .append(" && { echo \"已记录本版本 ").append(name).append(".$TS\"; CNT=$((CNT+1)); }\n");
            sb.append("fi\n");
        }
        sb.append("if [ $CNT -eq 0 ]; then echo '本版本 jar 未记录（文件不存在）'; fi\n");
        sb.append("echo \"SNAPSHOT_TS=$TS\"\n");
        sb.append("echo \"备份存放目录: $BD\"\n");
        return sb.toString();
    }

    /**
     * 按「版本」还原：备份目录里所有 {@code <jar名>.<TS>} 复制回发布目录，逐行输出 {@code RESTORED <jar名>}。
     * ts 为空（老格式备份）时按备份文件名整体还原。
     */
    private String rollbackVersionScript(DeployTarget t, String backupName, String ts) {
        String dir = ShellUtil.quote(trimSlash(t.getRemoteDir()));
        StringBuilder sb = new StringBuilder();
        sb.append("DIR=").append(dir).append("\n");
        sb.append("TS='").append(ts == null ? "" : ts).append("'\n");
        sb.append("N=0\n");
        sb.append("for d in ").append(backupDirListShell(t)).append("; do\n");
        sb.append("  [ -d \"$d\" ] || continue\n");
        if (ts == null) {
            sb.append("  f=\"$d/").append(ShellUtil.quote(backupName)).append("\"\n");
            sb.append("  if [ -f \"$f\" ]; then cp -p \"$f\" \"$DIR/")
                    .append(ShellUtil.quote(backupName)).append("\" && { echo \"RESTORED ")
                    .append(backupName).append("\"; N=$((N+1)); }; fi\n");
        } else {
            sb.append("  for f in \"$d\"/*.\"$TS\"; do\n");
            sb.append("    [ -f \"$f\" ] || continue\n");
            sb.append("    b=$(basename \"$f\")\n");
            // 同一时间戳下还有 conf 备份（xxx.yml.<TS>），这里只还原 jar
            sb.append("    case \"$b\" in *.jar.\"$TS\") ;; *) continue;; esac\n");
            sb.append("    name=\"${b%.$TS}\"\n");
            sb.append("    cp -p \"$f\" \"$DIR/$name\" && { echo \"RESTORED $name\"; N=$((N+1)); }\n");
            sb.append("  done\n");
        }
        sb.append("done\n");
        sb.append("if [ $N -eq 0 ]; then echo '备份文件不存在: ").append(backupName).append("'; exit 1; fi\n");
        sb.append("echo ROLLBACK_OK\n");
        return sb.toString();
    }

    /** 解析回滚脚本输出里的 {@code RESTORED <jar名>} 行 */
    private static List<String> restoredNames(String output) {
        List<String> list = new ArrayList<String>();
        if (output == null) {
            return list;
        }
        for (String line : output.split("\n")) {
            String s = line.trim();
            if (s.startsWith("RESTORED ")) {
                String n = s.substring("RESTORED ".length()).trim();
                if (!n.isEmpty() && !list.contains(n)) {
                    list.add(n);
                }
            }
        }
        return list;
    }

    /** 双引号内的 shell 转义：转义文件名里的 $ ` " \，避免拼接进 \"$BD/<名字>.$TS\" 时被展开 */
    private static String dq(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\' || c == '$' || c == '`') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** 从脚本输出里取出 {@code NAME=value} 这一行的值（没有则返回空串） */
    private static String shellVar(String output, String name) {
        if (output == null) {
            return "";
        }
        for (String line : output.split("\n")) {
            String s = line.trim();
            if (s.startsWith(name + "=")) {
                return s.substring(name.length() + 1).trim();
            }
        }
        return "";
    }

    /**
     * 前端类型备份：只把发布目录里的内容（不含外层目录层级）打包成 tar.gz。
     * 备份目录未配置时就地存在发布目录下（{@code 发布目录/dist.时间戳.tar.gz}，与 dist 同级）；
     * 配置了但目录不可用时回退到发布目录根目录。
     * 用「-C 发布目录 .」打包内容本身，与回滚时的「tar xzf -C 发布目录」解压保持一致。
     */
    private String frontendBackupScript(DeployTarget t) {
        return frontendBackupScript(t, t.deployFolderName());
    }

    private String frontendBackupScript(DeployTarget t, String folder) {
        String dir = trimSlash(frontendDir(t, folder));
        String base = lastSegment(dir);
        String remoteRoot = trimSlash(t.getRemoteDir());
        String defaultDir = trimSlash(t.effectiveBackupDir());
        // 备份目录位于发布目录内时，按相对 -C 目录（发布目录本身）的路径排除，tar 的 --exclude 需要相对路径才匹配
        String excludeRel = null;
        if (defaultDir.equals(dir)) {
            // 备份文件直接写在发布目录内，排除所有历史备份包，避免把自己打进包
            excludeRel = "*.tar.gz";
        } else if (defaultDir.startsWith(dir + "/")) {
            excludeRel = defaultDir.substring(dir.length() + 1);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("if [ -d ").append(ShellUtil.quote(dir))
                .append(" ] && [ -n \"$(ls -A ").append(ShellUtil.quote(dir)).append(" 2>/dev/null)\" ]; then\n");
        sb.append("  TS=$(date +%Y%m%d%H%M%S)\n");
        sb.append("  BD=").append(ShellUtil.quote(defaultDir)).append("\n");
        sb.append("  if ! mkdir -p \"$BD\" 2>/dev/null || [ ! -w \"$BD\" ]; then\n");
        sb.append("    echo \"备份目录不可用：$BD，改为在发布目录根目录备份\"\n");
        sb.append("    BD=").append(ShellUtil.quote(remoteRoot)).append("\n");
        sb.append("    mkdir -p \"$BD\" 2>/dev/null\n");
        sb.append("  fi\n");
        sb.append("  tar czf \"$BD/").append(dq(base)).append(".$TS.tar.gz\" -C ").append(ShellUtil.quote(dir));
        if (excludeRel != null) {
            sb.append(" --exclude=").append(ShellUtil.quote(excludeRel));
        }
        sb.append(" .");
        sb.append(" && echo \"已备份为 ").append(base).append(".$TS.tar.gz\"\n");
        sb.append("else\n");
        sb.append("  echo '远程发布目录为空或不存在，跳过备份'\n");
        sb.append("fi\n");
        return sb.toString();
    }

    /**
     * 备份可能落在「配置的备份目录」或「jar 包目录 / 发布目录」两处（后者是配置目录不可用时的回退位置），
     * 这里按顺序返回去重后的候选目录，供列出 / 清理 / 回滚查找使用。
     */
    private static List<String> backupCandidateDirs(DeployTarget t) {
        List<String> dirs = new ArrayList<String>();
        if (t.hasConfiguredBackupDir()) {
            String c = trimSlash(t.getBackupDir());
            if (!c.isEmpty()) {
                dirs.add(c);
            }
        }
        String def = trimSlash(t.effectiveBackupDir());
        if (!def.isEmpty() && !dirs.contains(def)) {
            dirs.add(def);
        }
        String root = trimSlash(t.getRemoteDir());
        // 备份脚本在「备份目录不可用」时会回退到发布目录（jar 包目录），所以这里始终把它当作候选位置
        if (!root.isEmpty() && !dirs.contains(root)) {
            dirs.add(root);
        }
        // 兼容历史默认位置 发布目录/backup，保证老备份仍能在回滚列表里看到、也能被清理
        String legacy = root.isEmpty() ? "" : root + "/backup";
        if (!legacy.isEmpty() && !dirs.contains(legacy)) {
            dirs.add(legacy);
        }
        return dirs;
    }

    private static String backupDirListShell(DeployTarget t) {
        StringBuilder sb = new StringBuilder();
        for (String d : backupCandidateDirs(t)) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(ShellUtil.quote(d));
        }
        return sb.toString();
    }

    /** 生成「在候选备份目录里找某个备份文件」的脚本片段，找到后把路径写进 $BF */
    private String locateBackupCommand(DeployTarget t, String backupName) {
        StringBuilder sb = new StringBuilder("BF=''\n");
        for (String d : backupCandidateDirs(t)) {
            String p = trimSlash(d) + "/" + backupName;
            sb.append("if [ -z \"$BF\" ] && [ -f ").append(ShellUtil.quote(p)).append(" ]; then BF=")
                    .append(ShellUtil.quote(p)).append("; fi\n");
        }
        return sb.toString();
    }

    /**
     * 前端类型「清空后更新」：直接删除发布目录（effectiveFrontendDir = 发布目录/文件夹名）整个目录，
     * 再重建空目录，让随后的上传 / 解压得到一个干净的目录，旧版本已删除的文件不会残留。
     * 备份逻辑保持原样（发布前已按 effectiveFrontendDir 打包到备份目录）。
     * 安全保护：仅当「文件夹名」为安全的子目录名时才会 rm -rf；
     * 文件夹名为空（目标即发布根目录本身，会连备份目录一并删除）或包含路径分隔符 / .. 时，
     * 禁止删除，跳过清空并按覆盖更新执行。
     */
    private String cleanFrontendScript(DeployTarget t) {
        return cleanFrontendScript(t, t.deployFolderName());
    }

    private String cleanFrontendScript(DeployTarget t, String folder) {
        String dir = trimSlash(frontendDir(t, folder));
        // 文件夹名由「本机发布路径」末级目录名或手动上传的压缩包名推导，仅含最后一级、不含路径分隔符，只需防范 ".."
        String fn = folder == null ? null : folder.trim();
        StringBuilder sb = new StringBuilder();
        boolean safe = !ShellUtil.isBlank(fn) && !fn.contains("..");
        if (safe) {
            sb.append("if [ -d ").append(ShellUtil.quote(dir)).append(" ]; then\n");
            sb.append("  rm -rf -- ").append(ShellUtil.quote(dir)).append("\n");
            sb.append("  echo '已删除发布目录: ").append(dir).append("'\n");
            sb.append("else\n");
            sb.append("  echo '发布目录不存在，跳过删除'\n");
            sb.append("fi\n");
            // 重建空目录，保证随后的 SFTP 上传 / cd 解压流程可用
            sb.append("mkdir -p ").append(ShellUtil.quote(dir)).append("\n");
            sb.append("echo '已重建发布目录: ").append(dir).append("'\n");
        } else {
            // 文件夹名为空时 effectiveFrontendDir 就是发布根目录本身，rm -rf 会连备份目录一并删除，
            // 为安全起见跳过清空，本次按覆盖更新执行
            sb.append("echo '文件夹名为空，目标为发布根目录，为安全起见跳过清空，本次按覆盖更新执行'\n");
        }
        return sb.toString();
    }

    /**
     * 读取本地 zip 的公共顶层目录名：所有条目都在同一个顶层目录下时返回该目录名，
     * 根上直接有文件（没有公共顶层目录）时返回 null。用于决定远程怎么解压，避免多套一层或漏一层目录。
     */
    private static String zipTopLevelDir(File zip) {
        java.util.LinkedHashSet<String> tops = new java.util.LinkedHashSet<String>();
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(new java.io.FileInputStream(zip))) {
            java.util.zip.ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String n = e.getName() == null ? "" : e.getName().replace('\\', '/');
                // 忽略空条目与 macOS 打包附带的 __MACOSX
                if (n.isEmpty() || n.startsWith("__MACOSX/")) {
                    continue;
                }
                int slash = n.indexOf('/');
                if (slash < 0) {
                    return null; // 根上有文件 → 没有公共顶层目录
                }
                tops.add(n.substring(0, slash));
                if (tops.size() > 1) {
                    return null;
                }
            }
        } catch (Exception ex) {
            return null;
        }
        return tops.size() == 1 ? tops.iterator().next() : null;
    }

    /**
     * 自动解压脚本：把服务器上的压缩包解到 {@code <发布目录>/<folder>}（备份、清空用的也是这个目录）。
     * <p>统一「先解到临时目录，再把内容择出来搬进 folder」的策略，避免出现
     * {@code dist/dist/...} 这种包内已有 dist 目录、又整体解进 dist 的套娃：
     * <ol>
     *   <li>临时目录里有与 folder 同名的目录（最常见：包内就是 dist/）→ 用它；</li>
     *   <li>否则临时目录只有一个顶层目录（如包内是 web/）→ 用它（相当于是改名）；</li>
     *   <li>否则（根上直接是文件 / 多个顶层项）→ 用整个临时目录内容。</li>
     * </ol>
     * 目标目录为空时直接 mv（同盘重命名，零拷贝），否则 {@code cp -a} 合并覆盖。
     * zip 优先 unzip，没有则退回 JDK 的 jar xf；7z 需要服务器安装 p7zip（7z / 7za / 7zr）。
     * 都不可用时明确失败，不会把未解压当成功。
     *
     * @param topDir 包内公共顶层目录，仅作说明用途（脚本自己按 folder 判断，兼容多顶层项的包）
     */
    private static String unzipScript(String remoteBase, String zipName, String folder, String topDir,
                                      ArchiveFormat fmt) {
        if (fmt == ArchiveFormat.SEVEN_Z) {
            return unzip7zScript(remoteBase, zipName, folder);
        }
        String base = ShellUtil.quote(remoteBase);
        String f = ShellUtil.quote(folder);
        StringBuilder sb = new StringBuilder();
        sb.append("cd ").append(base).append(" || exit 1\n");
        sb.append("B=\"$(pwd)\"\n");
        sb.append("Z=").append(ShellUtil.quote(zipName)).append("\n");
        sb.append("F=").append(f).append("\n");
        sb.append("T=\"$B/.extract-$$\"\n");
        sb.append("rm -rf \"$T\" && mkdir -p \"$T\" || exit 1\n");
        sb.append("if command -v unzip >/dev/null 2>&1; then\n");
        sb.append("  unzip -q -o \"$B/$Z\" -d \"$T\" || { rm -rf \"$T\"; echo '解压失败：unzip 返回错误，压缩包可能已损坏'; exit 1; }\n");
        sb.append("elif command -v jar >/dev/null 2>&1; then\n");
        sb.append("  ( cd \"$T\" && jar xf \"$B/$Z\" ) || { rm -rf \"$T\"; echo '解压失败：jar 解压出错'; exit 1; }\n");
        sb.append("else\n");
        sb.append("  rm -rf \"$T\"; echo '解压失败：服务器上既没有 unzip 也没有 jar 命令，请先安装 unzip'; exit 1\n");
        sb.append("fi\n");
        sb.append("rm -rf \"$T/__MACOSX\"\n");
        // 选出要搬进 F 的内容
        sb.append("S=\"$T/$F\"\n");
        sb.append("if [ ! -d \"$S\" ]; then\n");
        sb.append("  N=$(find \"$T\" -mindepth 1 -maxdepth 1 | wc -l | tr -d ' ')\n");
        sb.append("  if [ \"$N\" = \"1\" ]; then\n");
        sb.append("    ONE=$(find \"$T\" -mindepth 1 -maxdepth 1)\n");
        sb.append("    if [ -d \"$ONE\" ]; then S=\"$ONE\"; else S=\"$T\"; fi\n");
        sb.append("  else\n");
        sb.append("    S=\"$T\"\n");
        sb.append("  fi\n");
        sb.append("fi\n");
        sb.append("if [ \"$S\" != \"$T\" ]; then\n");
        sb.append("  if [ -d \"$B/$F\" ] && [ -n \"$(ls -A \"$B/$F\" 2>/dev/null)\" ]; then\n");
        sb.append("    cp -a \"$S/.\" \"$B/$F/\" || { rm -rf \"$T\"; exit 1; }\n");
        sb.append("  else\n");
        sb.append("    rm -rf \"$B/$F\" && mv \"$S\" \"$B/$F\" || { rm -rf \"$T\"; exit 1; }\n");
        sb.append("  fi\n");
        sb.append("else\n");
        sb.append("  mkdir -p \"$B/$F\" || { rm -rf \"$T\"; exit 1; }\n");
        sb.append("  cp -a \"$T/.\" \"$B/$F/\" || { rm -rf \"$T\"; exit 1; }\n");
        sb.append("fi\n");
        sb.append("rm -rf \"$T\" \"$B/$Z\" && echo '已解压到 ").append(remoteBase).append('/').append(folder).append("'\n");
        return sb.toString();
    }

    /**
     * 7z 解压脚本：解到临时目录后规整到 {@code <发布目录>/<folder>}。
     * 包内只有一个顶层目录时直接把它变成 folder（避免多套一层），否则把内容全部放进 folder。
     */
    private static String unzip7zScript(String remoteBase, String zipName, String folder) {
        String base = ShellUtil.quote(remoteBase);
        String f = ShellUtil.quote(folder);
        StringBuilder sb = new StringBuilder();
        sb.append("cd ").append(base).append(" || exit 1\n");
        sb.append("B=\"$(pwd)\"\n");
        sb.append("Z=").append(ShellUtil.quote(zipName)).append("\n");
        sb.append("F=").append(f).append("\n");
        sb.append("SEVEN=''\n");
        sb.append("for c in 7z 7za 7zr; do\n");
        sb.append("  if command -v \"$c\" >/dev/null 2>&1; then SEVEN=\"$c\"; break; fi\n");
        sb.append("done\n");
        sb.append("if [ -z \"$SEVEN\" ]; then\n");
        sb.append("  echo '解压失败：服务器上没有 7z 命令，无法解压 7z 包。请安装 p7zip"
                + "（CentOS: yum install -y p7zip / Ubuntu: apt-get install -y p7zip-full），"
                + "或改用 zip 打包后上传'; exit 1\n");
        sb.append("fi\n");
        sb.append("T=\"$B/.extract-$$\"\n");
        sb.append("rm -rf \"$T\" && mkdir -p \"$T\" || exit 1\n");
        sb.append("\"$SEVEN\" x -y -o\"$T\" \"$B/$Z\" >/dev/null || { rm -rf \"$T\"; "
                + "echo '解压失败：7z 返回错误，压缩包可能已损坏'; exit 1; }\n");
        sb.append("rm -rf \"$T/__MACOSX\"\n");
        sb.append("N=$(ls -A \"$T\" | wc -l | tr -d ' ')\n");
        sb.append("ONE=$(ls -A \"$T\" | head -n 1)\n");
        // 优先用与目标目录同名的顶层目录（如包内就是 dist/），其次唯一的顶层目录
        sb.append("SRC=''\n");
        sb.append("if [ -d \"$T/$F\" ]; then SRC=\"$T/$F\"\n");
        sb.append("elif [ \"$N\" = \"1\" ] && [ -d \"$T/$ONE\" ]; then SRC=\"$T/$ONE\"\n");
        sb.append("fi\n");
        sb.append("if [ -n \"$SRC\" ]; then\n");
        sb.append("  rm -rf \"$F\" && mv \"$SRC\" \"$F\" || exit 1\n");
        sb.append("else\n");
        sb.append("  rm -rf \"$F\" && mkdir -p \"$F\" || exit 1\n");
        sb.append("  for x in \"$T\"/* \"$T\"/.[!.]* \"$T\"/..?*; do\n");
        sb.append("    [ -e \"$x\" ] || continue\n");
        sb.append("    mv \"$x\" \"$F/\" || exit 1\n");
        sb.append("  done\n");
        sb.append("fi\n");
        sb.append("rm -rf \"$T\" \"$B/$Z\" && echo '已解压到 ")
                .append(remoteBase).append('/').append(folder).append("'\n");
        return sb.toString();
    }

    /** 清理历史备份：配置的备份目录与回退位置（jar 包目录 / 发布目录）都清理，各自保留最近 N 个 */
    private String cleanBackupScript(DeployTarget t) {
        int keep = Math.max(1, properties.getKeepBackupCount());
        StringBuilder sb = new StringBuilder();
        sb.append("KEEP=").append(keep).append("\n");
        sb.append("for d in ").append(backupDirListShell(t)).append("; do\n");
        sb.append("  [ -d \"$d\" ] || continue\n");
        if ("frontend".equals(t.getType())) {
            sb.append("  ( cd \"$d\" && ls -1t | grep -E ").append(ShellUtil.quote(frontendBackupRegex(t)))
                    .append(" | tail -n +$((KEEP+1))");
            sb.append(" | while read f; do rm -f \"$f\"; echo \"已清理 $d/$f\"; done )\n");
        } else {
            // 后端按「版本（时间戳）」保留：一次上传多个 jar 时同一版本占多条文件，
            // 按文件数清理会把 3 个 jar 的一次发布当成 3 个版本，历史很快被清光
            sb.append("  ( cd \"$d\" && ls -1 | grep -E ").append(ShellUtil.quote(backupPrefixRegex(t)))
                    .append(" | sed -E 's/.*\\.([0-9]{14})$/\\1/' | sort -r | uniq | tail -n +$((KEEP+1))");            sb.append(" | while read ts; do for f in \"$d\"/*.\"$ts\"; do [ -f \"$f\" ] || continue; ");
            sb.append("case \"$f\" in *.jar.\"$ts\") rm -f \"$f\"; echo \"已清理 $f\";; esac; done; done )\n");
        }
        sb.append("done\n");
        return sb.toString();
    }

    private String listBackupScript(DeployTarget t) {
        StringBuilder sb = new StringBuilder();
        sb.append("for d in ").append(backupDirListShell(t)).append("; do\n");
        sb.append("  [ -d \"$d\" ] || continue\n");
        if ("frontend".equals(t.getType())) {
            sb.append("  ( cd \"$d\" && ls -1t | grep -E ").append(ShellUtil.quote(frontendBackupRegex(t)))
                    .append(" | head -30 | while read f; do\n");
        } else {
            // 后端：列出所有 <jar名>.<时间戳>，多 jar 版本会在 Java 侧按时间戳聚合成一条历史版本，
            // 所以这里多取一些（300 条）避免同一版本的 jar 被截断
            sb.append("  ( cd \"$d\" && ls -1t | grep -E ").append(ShellUtil.quote(backupPrefixRegex(t)))
                    .append(" | head -300 | while read f; do\n");
        }
        sb.append("    echo \"$f|$(stat -c %s \"$f\" 2>/dev/null || echo 0)|");
        sb.append("$(date -r \"$f\" '+%Y-%m-%d %H:%M:%S' 2>/dev/null)\"\n");
        sb.append("  done )\n");
        sb.append("done\n");
        return sb.toString();
    }

    /**
     * 备份文件名的匹配正则：后端备份统一是 {@code <jar名>.<yyyyMMddHHmmss>}。
     * 不再按配置里记过的 jar 名枚举 —— 首次使用、jar 名带版本号、手工放进目录的包
     * 也会被备份，枚举式的正则会把它们漏在历史版本之外。
     */
    private static String backupPrefixRegex(DeployTarget t) {
        return "^.+\\.jar\\.[0-9]{14}$";
    }

    /** 前端备份包名（形如 ^web\.[0-9]{14}\.tar\.gz$），避免把发布根目录里无关的 tar.gz 当成备份清理掉 */
    private static String frontendBackupRegex(DeployTarget t) {
        // 部署子目录还没确定（旧配置 / 本机路径与上传文件都没提供）：备份目录里只会有本工具生成的
        // <目录名>.<时间戳>.tar.gz，此时放宽匹配，避免「文件明明在服务器上，历史版本却是空」。
        if (t.deployFolderName() == null) {
            return "^[A-Za-z0-9._-]+\\.[0-9]{14}\\.tar\\.gz$";
        }
        String base = lastSegment(trimSlash(t.effectiveFrontendDir()));
        return "^(" + regexEscape(base) + "\\.[0-9]{14}\\.tar\\.gz)$";
    }

    /**
     * 前端回滚的解压目标目录：优先按配置推导（remoteDir/子目录）；
     * 配置里没有子目录时从备份文件名推断（dist.20261203170319.tar.gz → remoteDir/dist），
     * 包名等于发布目录末级名时说明备份的就是发布目录本身，解回 remoteDir。
     */
    private static String frontendRestoreDir(DeployTarget t, String backupName) {
        String root = trimSlash(t.getRemoteDir());
        String folder = t.deployFolderName();
        if (folder == null && ShellUtil.isNotBlank(backupName)) {
            String prefix = backupName.replaceAll("(?i)\\.[0-9]{14}\\.tar\\.gz$", "");
            if (!prefix.isEmpty() && !prefix.equals(lastSegment(root))) {
                folder = prefix;
            }
        }
        return folder == null ? root : root + "/" + folder;
    }

    /**
     * 该配置参与进程识别 / 备份 / 回滚的 jar 文件名列表。
     * 自定义部署可能包含多个 jar；默认部署仅有一个。
     */
    private static List<String> jarNamesOf(DeployTarget t) {
        List<String> names = t.effectiveJarNames();
        if (names.isEmpty()) {
            names.add("");
        }
        return names;
    }

    /** 把 jar 文件名列表拼成 pgrep / grep -E 可用的扩展正则（转义元字符，避免点号被当成通配） */
    private static String jarRegex(DeployTarget t, boolean fullPath) {
        return jarRegex(jarNamesOf(t), t, fullPath);
    }

    /** 同上，但只用传入的 jar 名称集合（状态查询 / 启动复核只要主 jar 时用） */
    private static String jarRegex(List<String> names, DeployTarget t, boolean fullPath) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            if (ShellUtil.isBlank(n)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('|');
            }
            sb.append(regexEscape(fullPath ? t.jarPath(n) : n));
        }
        // 无任何 jar 名称时给一个不可能匹配的占位，避免空正则匹配到所有进程
        return sb.length() == 0 ? "deploy-target-no-jar" : sb.toString();
    }

    /** 正则元字符转义 */
    private static String regexEscape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ("\\^$.|?*+()[]{}".indexOf(c) >= 0) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 定位运行指定发布配置的全部 PID（自定义部署时可匹配多个 jar）。
     * <p>
     * 只按 jar 文件名匹配是不够的：生产与测试目录里可能放着同名的 jar，
     * 两个进程的命令行完全一样，无法区分（会显示同一个 PID，停止时还会一起被杀）。
     * 因此依次按下列依据收窄：
     * <ol>
     *   <li>进程工作目录在发布目录内（含 bin 等子目录；默认启动命令 {@code cd 发布目录 && java -jar ...} 即属此类）；</li>
     *   <li>命令行里出现 jar 的绝对路径（用 {@code -classpath}/{@code -jar} 加绝对路径启动时）。</li>
     * </ol>
     * 两条都不命中就返回空——宁可显示「未运行」，也不能猜：一旦把另一套环境的进程当成自己的，
     * 停止时就会误杀生产。确实无法靠进程信息识别的自定义命令，由 pid 文件兜底。
     * 同时排除本管理服务自身的进程与执行脚本的 shell。
     */
    private String pidListCommand(DeployTarget t) {
        return pidListCommand(t, jarNamesOf(t));
    }

    /**
     * 同上，但按指定的 jar 名称集合定位。用于「只关心主 jar」的场景（状态查询 / 启动复核）：
     * 多 jar 时调用方传入 {@link DeployTarget#monitorJarNames()} 即可只认主 jar。
     */
    private String pidListCommand(DeployTarget t, List<String> names) {
        String nameRe = ShellUtil.quote(jarRegex(names, t, false));
        String pathRe = ShellUtil.quote(jarRegex(names, t, true));
        String dir = ShellUtil.quote(ShellUtil.trimToEmpty(t.getRemoteDir()));
        StringBuilder sb = new StringBuilder();
        sb.append("DIR=").append(dir).append("; ");
        // 目录可能是软链，同时比较逻辑路径与物理路径
        sb.append("DIRP=$(cd \"$DIR\" 2>/dev/null && pwd -P); ");
        sb.append("CAND=$(pgrep -f ").append(nameRe).append(" 2>/dev/null); ");
        // 兜底：工作目录就在发布目录里的 java 进程（自定义启动命令可能是脚本 / -cp 方式，命令行里没有 jar 名）。
        // 只看 cwd 落在发布目录内的进程，不会误认其它环境的进程。
        sb.append("if [ -n \"$DIR\" ]; then ");
        sb.append("for q in $(ls /proc 2>/dev/null | grep -E '^[0-9]+$'); do ");
        sb.append("  CWD=$(readlink /proc/$q/cwd 2>/dev/null) || continue; ");
        sb.append("  case \"$CWD/\" in \"$DIR/\"*|\"$DIRP/\"*) ;; *) continue;; esac; ");
        sb.append("  CMD=$(tr '\\0' ' ' < /proc/$q/cmdline 2>/dev/null); ");
        sb.append("  case \"$CMD\" in *java*|*jar*) CAND=\"$CAND $q\";; esac; ");
        sb.append("done; fi; ");
        sb.append("OUT=''; ");
        sb.append("for q in $CAND; do ");
        // 排除执行脚本的 shell 自身（其命令行里就带着 jar 名）与本管理服务的进程；
        // 读 /proc/<pid>/cmdline 而不是 ps -o args=（不依赖 ps 版本，也不怕命令行被截断）
        sb.append("[ \"$q\" = \"$$\" ] && continue; ");
        sb.append("CMD=$(tr '\\0' ' ' < /proc/$q/cmdline 2>/dev/null); ");
        sb.append("case \"$CMD\" in ''|*pgrep*|*deploy-manager*) continue;; esac; ");
        sb.append("CWD=$(readlink /proc/$q/cwd 2>/dev/null); ");
        // 进程工作目录在发布目录内（含 bin 等子目录）即认为是该环境的进程
        sb.append("IN=0; ");
        sb.append("if [ -n \"$DIR\" ]; then case \"$CWD/\" in \"$DIR/\"*) IN=1;; esac; fi; ");
        sb.append("if [ \"$IN\" = \"0\" ] && [ -n \"$DIRP\" ]; then case \"$CWD/\" in \"$DIRP/\"*) IN=1;; esac; fi; ");
        sb.append("if [ \"$IN\" = \"1\" ]; then OUT=\"$OUT $q\"; continue; fi; ");
        // 命令行里带本发布目录（绝对路径启动，哪怕 jar 名没登记/被改过）也算
        sb.append("if [ -n \"$DIR\" ] && echo \"$CMD\" | grep -qF \"$DIR/\"; then OUT=\"$OUT $q\"; continue; fi; ");
        sb.append("if echo \"$CMD\" | grep -qE ").append(pathRe).append("; then OUT=\"$OUT $q\"; fi; ");
        sb.append("done; ");
        sb.append("echo $OUT");
        return sb.toString();
    }

    /**
     * 定位运行指定 jar 的进程 PID（多个时取第一个，用于展示与存活判断）。
     * <p>只按「状态查询用的 jar」匹配：配置了「主 jar 包」时只认它，避免多 jar 场景下
     * 把同目录另一个 jar 的 PID 当成主服务；未配置时与停止逻辑一致（任一 jar 命中）。
     */
    private String pidCommand(DeployTarget t) {
        return "pids=$(" + pidListCommand(t, t.monitorJarNames()) + "); echo $pids | awk '{print $1}'";
    }

    // ---------------------------------------------------------------- 工具

    /** 统一的命令执行入口：启用 su 时自动提权，未启用时普通执行 */
    private CommandResult exec(SshSession session, ServerConfig config, String script) {
        return session.execPrivileged(config, script);
    }

    private File saveUploadFile(ServerConfig config, DeployTarget target, MultipartFile file, String originalName) {
        try {
            String serverName = config.getName() == null ? "server"
                    : config.getName().replaceAll("[\\\\/:*?\"<>|\\s]", "_");
            String targetName = target.getName() == null ? "app"
                    : target.getName().replaceAll("[\\\\/:*?\"<>|\\s]", "_");
            File dir = new File(properties.getUploadDir(), serverName + "/" + targetName);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IllegalStateException("创建本地上传目录失败: " + dir.getAbsolutePath());
            }
            String ts = new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
            File target2 = new File(dir, ts + "-" + new File(originalName).getName());
            file.transferTo(target2.getAbsoluteFile());
            return target2;
        } catch (Exception e) {
            throw new IllegalStateException("保存上传文件失败: " + e.getMessage(), e);
        }
    }

    /**
     * 保存上传文件并<b>保留原始文件名</b>：自定义部署的启动命令按文件名引用 jar，
     * 因此落到本服务时不能加时间戳前缀。每次发布使用独立批次目录，发布完成后整体清理。
     */
    private File saveUploadFileKeepName(ServerConfig config, DeployTarget target, MultipartFile file, String originalName) {
        try {
            String serverName = config.getName() == null ? "server"
                    : config.getName().replaceAll("[\\\\/:*?\"<>|\\s]", "_");
            String targetName = target.getName() == null ? "app"
                    : target.getName().replaceAll("[\\\\/:*?\"<>|\\s]", "_");
            String ts = new SimpleDateFormat("yyyyMMddHHmmssSSS").format(new Date());
            File dir = new File(properties.getUploadDir(), serverName + "/" + targetName + "/" + ts + "-batch");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IllegalStateException("创建本地上传目录失败: " + dir.getAbsolutePath());
            }
            String safeName = new File(originalName == null ? "app.jar" : originalName).getName();
            File dest = new File(dir, safeName);
            file.transferTo(dest.getAbsoluteFile());
            return dest;
        } catch (Exception e) {
            throw new IllegalStateException("保存上传文件失败: " + e.getMessage(), e);
        }
    }

    private Map<String, String> parseKv(String output) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (output == null) {
            return map;
        }
        for (String line : output.split("\n")) {
            int i = line.indexOf('|');
            if (i > 0) {
                map.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
            }
        }
        return map;
    }

    private String firstLineWith(String output, String keyword) {
        if (output == null) {
            return "";
        }
        for (String line : output.split("\n")) {
            if (line.contains(keyword)) {
                return line.trim();
            }
        }
        return "";
    }

    private static String parentDir(String path) {
        if (path == null) {
            return "/tmp";
        }
        int i = path.lastIndexOf('/');
        return i > 0 ? path.substring(0, i) : "/";
    }

    private static String readableSize(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format("%.1fKB", Double.valueOf(kb));
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format("%.1fMB", Double.valueOf(mb));
        }
        return String.format("%.2fGB", Double.valueOf(mb / 1024.0));
    }

    /** 字节/秒 → 可读速度，如 1.2MB/s */
    private static String formatSpeed(long bps) {
        if (bps <= 0) {
            return "";
        }
        if (bps < 1024) {
            return bps + "B/s";
        }
        double kb = bps / 1024.0;
        if (kb < 1024) {
            return String.format("%.1fKB/s", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format("%.1fMB/s", mb);
        }
        return String.format("%.2fGB/s", mb / 1024.0);
    }

    private void closeQuietly(SshSession session) {
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }
}
