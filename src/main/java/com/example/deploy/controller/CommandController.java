package com.example.deploy.controller;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.example.deploy.model.CommandResult;
import com.example.deploy.model.CompleteResult;
import com.example.deploy.model.R;
import com.example.deploy.model.ServerConfig;
import com.example.deploy.service.OperationLogService;
import com.example.deploy.ssh.SshService;
import com.example.deploy.ssh.SshSession;
import com.example.deploy.store.ServerConfigStore;
import com.example.deploy.util.ShellUtil;

/**
 * 远程命令行执行接口：在目标服务器上执行任意 shell 命令并返回输出。
 *
 * <p>模拟「终端」交互：为每台服务器维护一个当前工作目录（cwd），
 * {@code cd} 切换目录后，后续命令都会在该目录下执行；每个执行结果都会带回
 * 其所在目录，便于前端像终端一样展示「当前目录 + 执行结果」。</p>
 *
 * <p>命令经 {@code execPrivileged} 执行（启用 su 时以 root 身份、走 login shell），
 * 便于在线排查问题、查看文件、执行临时脚本等。超长输出会被截断，避免响应过大。</p>
 */
@RestController
@RequestMapping("/api/servers/{id}")
public class CommandController {

    /** 单条 stdout / stderr 最大保留字符数，超出截断，防止前端卡顿 / 内存溢出 */
    private static final int MAX_STDOUT = 100000;
    private static final int MAX_STDERR = 50000;

    /** vi 在线编辑的单文件大小上限（字节），防止大文件 / 二进制文件把网页编辑器拖垮 */
    private static final long MAX_VI_SIZE = 2 * 1024 * 1024L;

    /** 形如 cd、cd /opt/app、cd ~、cd - 的目录切换命令（整条命令即 cd） */
    private static final Pattern CD_PATTERN = Pattern.compile("^\\s*cd(\\s+.*)?$");

    /** 裸 su：su、su -、su - root、su root（带 -c / -s 的不算，那些可以非交互执行） */
    private static final Pattern INTERACTIVE_SU = Pattern.compile("^\\s*su(\\s+(-\\s*)?([\\w.@-]+)?)?\\s*$");

    /** 输出里出现这些字样，说明命令在等密码 / 需要真终端 */
    private static final Pattern TTY_PROMPT_HINT = Pattern.compile(
            "(?i)(password:|password for|no tty present|terminal is required|must be run from a terminal"
                    + "|not a terminal|askpass|密码[：:]|需要密码|认证失败|鉴定故障|authentication failure)");

    /** 命令不存在：bash: ll: command not found / sh: foo: not found（组 1 为缺失的命令名） */
    private static final Pattern CMD_NOT_FOUND = Pattern.compile(
            "(?m)(?:^|\\s)[-\\w./]*sh:\\s*([\\w.@+/-]+):\\s*(?:command not found|not found)");

    /** 每台服务器（serverId）的终端当前目录，内存态，服务重启后回到登录默认目录 */
    private final ConcurrentMap<String, String> cwdCache = new ConcurrentHashMap<String, String>();

    /** 进行中的流式命令（sessionId -> 可中断句柄），用于 tail -f 等持续命令的停止 */
    private final ConcurrentMap<String, SshSession.StreamingExec> streamingMap =
            new ConcurrentHashMap<String, SshSession.StreamingExec>();

    private final ServerConfigStore store;
    private final SshService sshService;
    private final OperationLogService operationLogService;

    public CommandController(ServerConfigStore store, SshService sshService,
                             OperationLogService operationLogService) {
        this.store = store;
        this.sshService = sshService;
        this.operationLogService = operationLogService;
    }

    /**
     * 执行远程命令，返回 stdout / stderr / 退出码 / 耗时 / 所在目录。
     * 命令以登录账号身份执行；启用 su 时切换到目标用户（如 root）执行。
     *
     * @param reset 为 true 时先重置该服务器的终端目录（切服务器后首次执行可传）
     */
    @PostMapping("/exec")
    public R<CommandResult> exec(@PathVariable("id") String id,
                                 @RequestParam("command") String command,
                                 @RequestParam(value = "reset", required = false) Boolean reset,
                                 @RequestParam(value = "elevated", required = false) Boolean elevated) {
        if (ShellUtil.isBlank(command)) {
            throw new IllegalArgumentException("命令不能为空");
        }
        String cmd = command.trim();
        if (Boolean.TRUE.equals(reset)) {
            cwdCache.remove(id);
        }
        ServerConfig cfg = store.getForConnect(id);
        long begin = System.currentTimeMillis();
        boolean useSu = resolveElevated(cfg, elevated);
        // 裸 su（su / su - / su - root）：要交互输入密码，网页终端给不了输入，直接说明原因，
        // 否则会一直卡在「执行中」直到超时
        if (INTERACTIVE_SU.matcher(cmd).matches()) {
            CommandResult r = suUnsupportedResult(cfg, id, cmd, useSu);
            operationLogService.record(cfg, "EXEC", false, System.currentTimeMillis() - begin, "交互式 su 不支持");
            return R.ok(r);
        }
        try (SshSession s = sshService.open(cfg)) {
            // 网页终端是非交互 shell，远端的 alias 不会被展开；ll / la 这类常用别名按内置表展开
            String run = expandBuiltinAlias(cmd);
            CommandResult r = isCdCommand(run)
                    ? execCd(s, cfg, id, run, useSu)
                    : execAtCwd(s, cfg, id, run, useSu);
            truncate(r);
            addTtyHint(r);
            addNotFoundHint(r);
            operationLogService.record(cfg, "EXEC", r.isSuccess(), System.currentTimeMillis() - begin,
                    ShellUtil.abbreviate(run, 200));
            return R.ok(r);
        } catch (Exception e) {
            operationLogService.record(cfg, "EXEC", false, System.currentTimeMillis() - begin, e.getMessage());
            throw e;
        }
    }

    /**
     * 本次执行是否用 su 提权：
     * <ul>
     *   <li>前端传了 elevated（终端里的「执行身份」下拉）→ 以它为准，只要配置了 su 密码就允许，
     *       不要求开启「默认提权」，这样可以不自动切 root、只在需要时手动切；</li>
     *   <li>没传（旧页面 / 发布等其它入口）→ 沿用服务器配置的「默认提权」。</li>
     * </ul>
     */
    private boolean resolveElevated(ServerConfig cfg, Boolean elevated) {
        if (cfg == null || ShellUtil.isBlank(cfg.getSuPassword())) {
            return false;
        }
        return elevated != null ? elevated : cfg.isSuEnabled();
    }

    /** 是否配置了 su 凭据（有密码即可手动提权，不要求勾选「默认提权」） */
    private boolean suConfigured(ServerConfig cfg) {
        return cfg != null && ShellUtil.isNotBlank(cfg.getSuPassword());
    }

    /**
     * 构造「交互式 su 不支持」的结果：按服务器是否已开启 su 提权给出不同建议，
     * 直接显示在终端输出里，而不是让用户对着「执行中」等 3 分钟超时。
     */
    private CommandResult suUnsupportedResult(ServerConfig cfg, String id, String cmd, boolean useSu) {
        CommandResult r = new CommandResult(cmd);
        r.setExitCode(1);
        StringBuilder sb = new StringBuilder();
        if (useSu) {
            sb.append("当前终端已是提权身份（").append(cfg.effectiveSuUser()).append("），不需要再敲 su。");
        } else if (suConfigured(cfg)) {
            sb.append("当前终端选的是「登录账号」身份，所以 su 无法执行（网页终端不能输入密码）。\n")
              .append("把终端工具栏的「执行身份」切到 ")
              .append(cfg.effectiveSuUser()).append("（提权）即可，不用敲 su。");
        } else {
            sb.append("网页终端不支持交互式 su（无法输入密码），所以这条命令不会执行。\n")
              .append("需要 root 权限，二选一：\n")
              .append("  1) 打开该服务器的「编辑」→「提权（登录后切换用户）」勾选并填写 su 密码，\n")
              .append("     之后终端与发布的所有命令都会以 root 执行；\n")
              .append("  2) 用免密 sudo：sudo -n <命令>（需要该账号已配置 NOPASSWD）。");
        }
        r.setStderr(sb.toString());
        r.setUser(execUser(cfg, useSu));
        String cwd = cwdCache.get(id);
        r.setCwd(cwd);
        return r;
    }

    /** 输出里出现密码 / TTY 提示时，追加一句网页终端的能力说明，避免用户以为是卡住 */
    private void addTtyHint(CommandResult r) {
        if (r == null || r.isSuccess()) {
            return;
        }
        String out = (r.getStdout() == null ? "" : r.getStdout())
                + " " + (r.getStderr() == null ? "" : r.getStderr());
        if (TTY_PROMPT_HINT.matcher(out).find()) {
            String tip = "\n[提示] 该命令需要交互输入（密码 / 终端 TTY），网页终端不支持；"
                    + "需要 root 请在服务器配置里开启 su 提权，或使用免密 sudo -n。";
            r.setStderr((r.getStderr() == null ? "" : r.getStderr()) + tip);
        }
    }

    /**
     * 命令不存在（127）时补一句原因：网页终端用 {@code bash -c} 非交互执行，
     * 不会展开 shell 别名，所以 ll / la 这类 alias 用不了，给出等价命令。
     */
    private void addNotFoundHint(CommandResult r) {
        if (r == null || r.getExitCode() != 127) {
            return;
        }
        String out = (r.getStdout() == null ? "" : r.getStdout())
                + " " + (r.getStderr() == null ? "" : r.getStderr());
        Matcher m = CMD_NOT_FOUND.matcher(out);
        if (!m.find()) {
            return;
        }
        String name = m.group(1);
        StringBuilder tip = new StringBuilder("\n[提示] 「").append(name)
                .append("」不是可执行程序：网页终端以非交互方式执行命令，不加载 shell 别名（alias）。");
        String eq = aliasEquivalent(name);
        if (eq != null) {
            tip.append("「").append(name).append("」等价于 ").append(eq).append("。");
        }
        r.setStderr((r.getStderr() == null ? "" : r.getStderr()) + tip);
    }

    /** 常见 ls 别名 → 等价命令，仅用于命令不存在时的提示文案 */
    private String aliasEquivalent(String name) {
        if ("ll".equals(name)) {
            return "ls -l（Ubuntu 上是 ls -alF）";
        }
        if ("la".equals(name)) {
            return "ls -a";
        }
        if ("l".equals(name)) {
            return "ls -CF";
        }
        if ("l.".equals(name)) {
            return "ls -d .*";
        }
        return null;
    }

    /**
     * 网页终端的内置别名表：网页终端用 {@code bash -c} 非交互执行，远端 profile 里定义的
     * alias（ll、la 等）不会生效，这里把最常用的几个只读别名直接展开成等价命令，
     * 让习惯用法可以直接用。只映射这几个安全的只读命令，不做通用别名解析。
     */
    private static final Map<String, String> BUILTIN_ALIASES = new LinkedHashMap<String, String>();

    static {
        BUILTIN_ALIASES.put("ll", "ls -l");
        BUILTIN_ALIASES.put("la", "ls -a");
        BUILTIN_ALIASES.put("l", "ls -CF");
        BUILTIN_ALIASES.put("l.", "ls -d .*");
    }

    /** 把命令的第一个词按内置别名表展开，如 {@code ll -h} → {@code ls -l -h} */
    private String expandBuiltinAlias(String cmd) {
        if (cmd == null || cmd.isEmpty()) {
            return cmd;
        }
        int i = 0;
        while (i < cmd.length() && !Character.isWhitespace(cmd.charAt(i))) {
            i++;
        }
        String first = cmd.substring(0, i);
        String mapped = BUILTIN_ALIASES.get(first);
        return mapped == null ? cmd : mapped + cmd.substring(i);
    }

    /** 重置该服务器的终端当前目录（回到登录默认目录） */
    @PostMapping("/exec/reset")
    public R<Void> resetCwd(@PathVariable("id") String id) {
        cwdCache.remove(id);
        return R.ok();
    }

    /**
     * Tab 自动补全：解析输入行最后一个词作为前缀。
     * <ul>
     *   <li><b>命令位</b>（行首、管道 / &amp;&amp; / ; 之后、sudo / nohup 等前缀命令之后）：
     *       用 {@code compgen -c} 补全命令名；</li>
     *   <li><b>参数位</b>：在终端当前目录（cwd）下用 {@code compgen} 匹配候选路径，
     *       cd 类命令只补全目录，其他命令补全文件与目录；目录候选以 "/" 结尾。</li>
     * </ul>
     * 补全失败时静默返回空候选，不影响终端使用。
     */
    @PostMapping("/exec/complete")
    public R<CompleteResult> complete(@PathVariable("id") String id,
                                      @RequestParam("input") String input,
                                      @RequestParam(value = "elevated", required = false) Boolean elevated) {
        ServerConfig cfg = store.getForConnect(id);
        boolean useSu = resolveElevated(cfg, elevated);
        String prefix = lastToken(input);
        boolean dirOnly = isCdCommand(ShellUtil.trimToEmpty(input));
        boolean commandPos = !dirOnly && isCommandPosition(input);
        try (SshSession s = sshService.open(cfg)) {
            if (commandPos) {
                return R.ok(completeCommand(s, cfg, id, prefix, useSu));
            }
            return R.ok(completeAtCwd(s, cfg, id, prefix, dirOnly, useSu));
        }
    }

    /**
     * 流式执行命令（tail -f、top 等持续输出命令）：SSE 实时推送输出，支持中途停止。
     * 前端用 EventSource 订阅「out」事件（实时输出片段）与「exit」事件（退出码）；
     * 需要停止时调用 {@code POST /exec/stream/{sessionId}/stop} 断开远端进程。
     */
    @GetMapping("/exec/stream")
    public SseEmitter stream(@PathVariable("id") String id,
                             @RequestParam("command") String command,
                             @RequestParam("sessionId") String sessionId,
                             @RequestParam(value = "elevated", required = false) Boolean elevated) {
        ServerConfig cfg = store.getForConnect(id);
        final boolean useSu = resolveElevated(cfg, elevated);
        String cwd = cwdCache.get(id);
        final String cmd = command.trim();
        final String full = ShellUtil.isNotBlank(cwd)
                ? "cd " + ShellUtil.quote(cwd) + " && " + cmd
                : cmd;
        final SseEmitter emitter = new SseEmitter(0L); // 不设超时，直到命令结束或停止
        emitter.onCompletion(new Runnable() {
            @Override
            public void run() {
                stopStreaming(sessionId);
            }
        });
        emitter.onTimeout(new Runnable() {
            @Override
            public void run() {
                stopStreaming(sessionId);
            }
        });
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                SshSession.StreamingExec se = null;
                try (SshSession s = sshService.open(cfg)) {
                    final SshSession.StreamingExec[] holder = new SshSession.StreamingExec[1];
                    se = s.execStreaming(cfg, full, useSu, new SshSession.OutputListener() {
                        @Override
                        public void onOutput(String chunk) {
                            try {
                                emitter.send(SseEmitter.event().name("out").data(chunk));
                            } catch (Exception e) {
                                // 客户端已断开，中断远端命令
                                if (holder[0] != null) {
                                    holder[0].stop();
                                }
                            }
                        }

                        @Override
                        public void onExit(int code) {
                            try {
                                emitter.send(SseEmitter.event().name("exit").data(code));
                            } catch (Exception ignored) {
                                // ignore
                            } finally {
                                emitter.complete();
                            }
                        }
                    });
                    holder[0] = se;
                    streamingMap.put(sessionId, se);
                } catch (Exception e) {
                    try {
                        emitter.send(SseEmitter.event().name("out").data("\n[执行异常] " + e.getMessage()));
                    } catch (Exception ignored) {
                        // ignore
                    }
                    emitter.complete();
                } finally {
                    streamingMap.remove(sessionId);
                }
            }
        }, "stream-" + sessionId);
        worker.setDaemon(true);
        worker.start();
        return emitter;
    }

    /** 停止进行中的流式命令（断开远端 exec 通道） */
    @PostMapping("/exec/stream/{sessionId}/stop")
    public R<Void> stopStream(@PathVariable("id") String id,
                              @PathVariable("sessionId") String sessionId) {
        stopStreaming(sessionId);
        return R.ok();
    }

    private void stopStreaming(String sessionId) {
        SshSession.StreamingExec se = streamingMap.remove(sessionId);
        if (se != null) {
            se.stop();
        }
    }

    /** 取输入行最后一个词（Tab 补全的前缀）；无空格则整行作为前缀 */
    private String lastToken(String input) {
        if (input == null) {
            return "";
        }
        int sp = input.lastIndexOf(' ');
        return sp >= 0 ? input.substring(sp + 1) : input;
    }

    /** 在终端 cwd 下执行 compgen 匹配候选，返回目录（带 / 后缀）+ 文件 */
    private CompleteResult completeAtCwd(SshSession s, ServerConfig cfg, String id,
                                         String prefix, boolean dirOnly, boolean useSu) {
        String cwd = cwdCache.get(id);
        CompleteResult out = new CompleteResult();
        out.setCwd(cwd);
        StringBuilder script = new StringBuilder();
        if (ShellUtil.isNotBlank(cwd)) {
            script.append("cd ").append(ShellUtil.quote(cwd)).append(" && ");
        }
        script.append("echo '__COMP_D__'; ")
              .append("compgen -d -- ").append(ShellUtil.quote(prefix)).append("; ");
        if (!dirOnly) {
            script.append("echo '__COMP_F__'; ")
                  .append("compgen -f -- ").append(ShellUtil.quote(prefix)).append("; ");
        }
        script.append("echo '__COMP_E__'");
        CommandResult r = run(s, cfg, script.toString(), useSu);
        if (!r.isSuccess()) {
            return out;
        }
        Set<String> dirs = new LinkedHashSet<String>();
        List<String> files = new ArrayList<String>();
        parseCompSections(r.getOutput(), dirs, files);
        List<String> candidates = new ArrayList<String>();
        for (String d : dirs) {
            candidates.add(d + "/");
        }
        for (String f : files) {
            if (!dirs.contains(f)) {
                candidates.add(f);
            }
        }
        out.setCandidates(candidates);
        return out;
    }

    /**
     * 命令位补全：列出登录 shell 里可执行的命令（PATH 里的可执行文件 + shell 内建）中以 prefix 开头的项。
     * 与执行环境一致——走 login shell，PATH 与真正执行命令时相同。
     */
    private CompleteResult completeCommand(SshSession s, ServerConfig cfg, String id, String prefix, boolean useSu) {
        CompleteResult out = new CompleteResult();
        out.setCwd(cwdCache.get(id));
        out.setMode("command");
        // 空前缀（如刚敲完 "sudo "）不列全部命令：几千条既慢又没法选
        if (ShellUtil.isBlank(prefix)) {
            return out;
        }
        String script = "echo '__COMP_C__'; compgen -c -- " + ShellUtil.quote(prefix)
                + " 2>/dev/null | sort -u | head -n 300; echo '__COMP_E__'";
        CommandResult r = run(s, cfg, script, useSu);
        if (!r.isSuccess()) {
            return out;
        }
        List<String> candidates = new ArrayList<String>();
        // 内置别名（ll / la 等）不是真实可执行文件，compgen -c 里没有，这里补在最前面
        for (String alias : BUILTIN_ALIASES.keySet()) {
            if (alias.startsWith(prefix)) {
                candidates.add(alias);
            }
        }
        List<String> cmds = new ArrayList<String>();
        parseCompCommands(r.getOutput(), cmds);
        for (String c : cmds) {
            if (!candidates.contains(c)) {
                candidates.add(c);
            }
        }
        out.setCandidates(candidates);
        return out;
    }

    /** 解析命令补全输出：__COMP_C__ 与 __COMP_E__ 之间的每一行是一个命令名 */
    private void parseCompCommands(String out, List<String> candidates) {
        if (out == null) {
            return;
        }
        boolean inCmds = false;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if ("__COMP_C__".equals(t)) {
                inCmds = true;
            } else if ("__COMP_E__".equals(t)) {
                inCmds = false;
            } else if (inCmds && t.length() > 0) {
                candidates.add(t);
            }
        }
    }

    /** 解析 compgen 输出：__COMP_D__ 段为目录、__COMP_F__ 段为文件（su 密码提示等噪声行被忽略） */
    private void parseCompSections(String out, Set<String> dirs, List<String> files) {
        if (out == null) {
            return;
        }
        boolean inDirs = false;
        boolean inFiles = false;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if ("__COMP_D__".equals(t)) {
                inDirs = true;
                inFiles = false;
            } else if ("__COMP_F__".equals(t)) {
                inDirs = false;
                inFiles = true;
            } else if ("__COMP_E__".equals(t)) {
                inDirs = false;
                inFiles = false;
            } else if (t.length() > 0) {
                if (inDirs) {
                    dirs.add(t);
                } else if (inFiles) {
                    files.add(t);
                }
            }
        }
    }

    /** 判断整条命令是否为目录切换命令 */
    private boolean isCdCommand(String cmd) {
        return CD_PATTERN.matcher(cmd).matches();
    }

    /** 这些词后面跟的仍然是「命令名」（sudo ls、nohup java …），补全时应按命令补 */
    private static final Set<String> PREFIX_COMMANDS = new LinkedHashSet<String>(java.util.Arrays.asList(
            "sudo", "doas", "su", "nohup", "time", "exec", "command", "builtin", "env", "watch", "xargs", "do", "then"));

    /** 命令分隔符：它们后面是新的一条命令 */
    private static final Set<String> COMMAND_SEPARATORS = new LinkedHashSet<String>(java.util.Arrays.asList(
            "|", "||", "&&", ";", "&", "(", "{"));

    /**
     * 判断光标所在的那个词是不是「命令名」的位置（决定 Tab 时补命令还是补路径）：
     * <ol>
     *   <li>行首（还没敲任何词）；</li>
     *   <li>管道 / &amp;&amp; / ; 等分隔符之后，如 {@code cat a.log | gr}；</li>
     *   <li>sudo / nohup / time 等前缀命令之后（允许带少量参数，如 {@code sudo -u root}）。</li>
     * </ol>
     * 其余情况都按路径补全。
     */
    private boolean isCommandPosition(String input) {
        String s = input == null ? "" : input;
        // 去掉尾部空白，取「光标前最后一个词」与它前面的部分
        String trimmed = s.replaceAll("\\s+$", "");
        if (trimmed.isEmpty()) {
            return true;
        }
        int sp = -1;
        for (int i = trimmed.length() - 1; i >= 0; i--) {
            char c = trimmed.charAt(i);
            if (c == ' ' || c == '\t') {
                sp = i;
                break;
            }
        }
        String before = sp >= 0 ? trimmed.substring(0, sp).trim() : "";
        String last = sp >= 0 ? trimmed.substring(sp + 1) : trimmed;
        // 行首：第一个词就是命令名
        if (before.isEmpty()) {
            return true;
        }
        // 还没敲完的分隔符（如 "cat x |" 且光标紧跟其后）也算命令位
        if (endsWithSeparator(last)) {
            return true;
        }
        String[] words = before.split("\\s+");
        if (words.length == 0) {
            return true;
        }
        String lastWord = words[words.length - 1];
        // 分隔符可能黏在前一个词上（echo hi; systemc、make && tar）
        if (COMMAND_SEPARATORS.contains(lastWord) || endsWithSeparator(lastWord)) {
            return true;
        }
        // sudo -u root <Tab> 之类：首词是前缀命令，且后面只有它自己的选项 / 选项值
        if (!PREFIX_COMMANDS.contains(words[0])) {
            return false;
        }
        if (words.length == 1) {
            return true;
        }
        if (words.length == 2) {
            return words[1].startsWith("-");
        }
        return words.length == 3 && words[1].startsWith("-") && !words[2].startsWith("-");
    }

    /** 词尾是否为命令分隔符（| ; & ( {），用于识别 "cat a.log |" / "echo hi;" 这类命令位 */
    private static boolean endsWithSeparator(String w) {
        if (w == null || w.isEmpty()) {
            return false;
        }
        char c = w.charAt(w.length() - 1);
        return c == '|' || c == ';' || c == '&' || c == '(' || c == '{';
    }

    /**
     * 执行 cd：切换到目标目录并 pwd 确认，成功后更新该服务器的 cwd；
     * 失败时保留原目录并把错误作为输出返回。
     */
    private CommandResult execCd(SshSession s, ServerConfig cfg, String id, String cmd, boolean useSu) {
        String target = cmd.length() > 2 ? cmd.substring(cmd.indexOf("cd") + 2).trim() : "";
        String base = cwdCache.get(id);
        String dirCmd;
        if (target.isEmpty()) {
            dirCmd = "cd && pwd && echo '---LIST---' && ls -F";
        } else if ("-".equals(target)) {
            dirCmd = "cd - && pwd && echo '---LIST---' && ls -F";
        } else if ("~".equals(target)) {
            dirCmd = "cd \"$HOME\" && pwd && echo '---LIST---' && ls -F";
        } else if (target.startsWith("~/")) {
            dirCmd = "cd \"$HOME\"/" + ShellUtil.quote(target.substring(2))
                    + " && pwd && echo '---LIST---' && ls -F";
        } else {
            dirCmd = "cd " + ShellUtil.quote(target) + " && pwd && echo '---LIST---' && ls -F";
        }
        // 每次执行都是全新会话（shell 状态不保留），须先进入终端当前目录，
        // 相对路径（cd logs、cd ..、cd sub/）才能基于当前目录正确解析
        String full = ShellUtil.isNotBlank(base)
                ? "cd " + ShellUtil.quote(base) + " && " + dirCmd
                : dirCmd;
        CommandResult r = run(s, cfg, full, useSu);
        r.setUser(execUser(cfg, useSu));
        if (r.isSuccess()) {
            // 分隔符前是 pwd 结果（su 提权时最前面可能有「密码：」提示，取最后非空行）；
            // 分隔符后是 ls -F 列出的目录内容
            String pwd = lastNonEmptyLine(sectionBefore(r.getOutput(), "---LIST---"));
            if (ShellUtil.isNotBlank(pwd)) {
                cwdCache.put(id, pwd);
                r.setCwd(pwd);
                String listing = sectionAfter(r.getOutput(), "---LIST---");
                r.setStdout("已切换到目录：" + pwd
                        + (ShellUtil.isBlank(listing) ? "" : "\n" + listing));
                r.setStderr("");
            } else {
                r.setCwd(cwdCache.get(id));
            }
        } else {
            r.setCwd(cwdCache.get(id));
            String err = r.getOutput();
            r.setStdout("切换目录失败：" + (ShellUtil.isBlank(err) ? "目标目录不存在或无权限" : err.trim()));
            r.setStderr("");
        }
        return r;
    }

    /** 在 cwd 目录下执行普通命令，并把所在目录带回结果 */
    private CommandResult execAtCwd(SshSession s, ServerConfig cfg, String id, String cmd, boolean useSu) {
        String cwd = cwdCache.get(id);
        String full = ShellUtil.isNotBlank(cwd)
                ? "cd " + ShellUtil.quote(cwd) + " && " + cmd
                : cmd;
        CommandResult r = run(s, cfg, full, useSu);
        r.setCwd(cwd);
        r.setUser(execUser(cfg, useSu));
        return r;
    }

    /** 按所选身份执行：useSu 时走 su 提权（root），否则用登录账号直接执行 */
    private CommandResult run(SshSession s, ServerConfig cfg, String script, boolean useSu) {
        return useSu ? s.execPrivileged(cfg, script, true) : s.exec(script);
    }

    /** 命令实际执行身份：开启 su 提权时为目标用户（默认 root），否则为登录账号 */
    private String execUser(ServerConfig cfg) {
        return execUser(cfg, cfg != null && cfg.isSuEnabled());
    }

    /** 命令实际执行身份（按本次选择）：useSu 时为提权目标用户，否则为登录账号 */
    private String execUser(ServerConfig cfg, boolean useSu) {
        if (cfg == null) {
            return "";
        }
        return useSu ? cfg.effectiveSuUser() : cfg.getUsername();
    }

    /** 取输出中最后一个非空行（su 提权时前面可能有「密码：」提示，需取最后的 pwd 结果） */
    private String lastNonEmptyLine(String text) {
        if (ShellUtil.isBlank(text)) {
            return "";
        }
        String last = "";
        for (String l : text.split("\n")) {
            if (l.trim().length() > 0) {
                last = l.trim();
            }
        }
        return last;
    }

    /** 取文本中分隔符之前的片段；无分隔符时返回全文 */
    private String sectionBefore(String text, String marker) {
        int idx = text == null ? -1 : text.indexOf(marker);
        return idx >= 0 ? text.substring(0, idx) : text;
    }

    /** 取文本中分隔符之后的片段（去除首尾空白）；无分隔符时返回空串 */
    private String sectionAfter(String text, String marker) {
        if (text == null) {
            return "";
        }
        int idx = text.indexOf(marker);
        return idx >= 0 ? text.substring(idx + marker.length()).trim() : "";
    }

    /** 截断过长输出，避免一次命令把整个大文件回传导致前端卡死 */
    private void truncate(CommandResult r) {
        if (r == null) {
            return;
        }
        String out = r.getStdout();
        if (out != null && out.length() > MAX_STDOUT) {
            r.setStdout(out.substring(0, MAX_STDOUT)
                    + "\n...(输出过长，已截断，共 " + out.length() + " 字符)");
        }
        String err = r.getStderr();
        if (err != null && err.length() > MAX_STDERR) {
            r.setStderr(err.substring(0, MAX_STDERR)
                    + "\n...(已截断，共 " + err.length() + " 字符)");
        }
    }

    /**
     * vi 在线编辑：加载远程文件内容（命令行页面拦截 vi/vim 命令后调用）。
     * path 支持相对路径（基于终端 cwd）与绝对路径；文件不存在时 exists=false，
     * 前端按「新文件」展示（保存时创建），与 vi 行为一致。
     * 文件读取走 /tmp 中转 + 提权 cp，root-only 文件也能读到。
     */
    @PostMapping("/exec/vi/load")
    public R<Map<String, Object>> viLoad(@PathVariable("id") String id,
                                         @RequestBody Map<String, String> body) {
        String path = body == null ? null : body.get("path");
        if (ShellUtil.isBlank(path)) {
            throw new IllegalArgumentException("缺少文件路径");
        }
        ServerConfig cfg = store.getForConnect(id);
        long begin = System.currentTimeMillis();
        try (SshSession s = sshService.open(cfg)) {
            String abs = resolveAbsolute(s, cfg, body.get("cwd"), path);
            String kind = lastNonEmptyLine(s.execPrivileged(cfg, "if [ -d " + ShellUtil.quote(abs)
                    + " ]; then echo DIR; elif [ -e " + ShellUtil.quote(abs)
                    + " ]; then echo FILE; else echo MISSING; fi").getOutput());
            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("path", abs);
            res.put("exists", !"MISSING".equals(kind));
            res.put("dir", "DIR".equals(kind));
            res.put("content", "");
            if (!"FILE".equals(kind)) {
                operationLogService.record(cfg, "VI_LOAD", true, System.currentTimeMillis() - begin,
                        "路径 " + abs + (Boolean.TRUE.equals(res.get("dir")) ? "（目录）" : "（新文件）"));
                return R.ok(res);
            }
            long size = s.remoteSize(abs);
            if (size > MAX_VI_SIZE) {
                throw new IllegalStateException("文件过大（" + size + "B），超过在线编辑上限 "
                        + MAX_VI_SIZE + "B，请下载后编辑");
            }
            String deployStaging = s.stagingPath("deploy-staging");
            String staging = deployStaging + "/" + UUID.randomUUID().toString().replace("-", "") + "-vi.tmp";
            s.mkdirs(deployStaging);
            CommandResult stage = s.execPrivileged(cfg, "cp -f " + ShellUtil.quote(abs) + " "
                    + ShellUtil.quote(staging) + " && chmod +r " + ShellUtil.quote(staging));
            if (!stage.isSuccess()) {
                String hint = ShellUtil.isNotBlank(stage.getOutput()) ? stage.getOutput().trim() : "复制文件失败";
                if (hint.toLowerCase().contains("permission denied")) {
                    hint = "无读权限（Permission denied）：请开启「su 切换 root」后重试";
                }
                throw new IllegalStateException("读取文件失败: " + ShellUtil.abbreviate(hint, 200));
            }
            try {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                s.downloadToStream(staging, buf);
                res.put("content", new String(buf.toByteArray(), StandardCharsets.UTF_8));
                res.put("size", size);
            } finally {
                s.execRaw("rm -f " + ShellUtil.quote(staging));
            }
            operationLogService.record(cfg, "VI_LOAD", true, System.currentTimeMillis() - begin,
                    "路径 " + abs + "（" + size + "B）");
            return R.ok(res);
        } catch (Exception e) {
            operationLogService.record(cfg, "VI_LOAD", false, System.currentTimeMillis() - begin, e.getMessage());
            throw e;
        }
    }

    /**
     * vi 在线编辑：保存内容回远程文件（相当于 :wq! / :w）。
     * 写入走 /tmp 中转 + 提权 cp 覆盖，兼容目标目录仅 root 可写的场景；
     * 文件不存在时由 cp 创建（新文件）。
     */
    @PostMapping("/exec/vi/save")
    public R<Map<String, Object>> viSave(@PathVariable("id") String id,
                                         @RequestBody Map<String, String> body) {
        String path = body == null ? null : body.get("path");
        String content = body == null ? null : body.get("content");
        if (ShellUtil.isBlank(path) || !path.trim().startsWith("/") || path.trim().equals("/")) {
            throw new IllegalArgumentException("保存路径必须是绝对路径");
        }
        String target = path.trim();
        if (target.endsWith("/")) {
            throw new IllegalArgumentException("保存路径不能是目录: " + target);
        }
        if (content == null) {
            content = "";
        }
        if (content.length() > MAX_VI_SIZE) {
            throw new IllegalStateException("内容过大（" + content.length() + "B），超过保存上限 "
                    + MAX_VI_SIZE + "B");
        }
        ServerConfig cfg = store.getForConnect(id);
        long begin = System.currentTimeMillis();
        File tmp = null;
        try (SshSession s = sshService.open(cfg)) {
            String kind = lastNonEmptyLine(s.execPrivileged(cfg, "if [ -d " + ShellUtil.quote(target)
                    + " ]; then echo DIR; else echo OK; fi").getOutput());
            if ("DIR".equals(kind)) {
                throw new IllegalStateException("目标是目录，无法保存: " + target);
            }
            tmp = File.createTempFile("vi-save-", ".txt");
            Files.write(tmp.toPath(), content.getBytes(StandardCharsets.UTF_8));
            s.uploadViaStaging(tmp, target, null);
            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("path", target);
            res.put("size", content.getBytes(StandardCharsets.UTF_8).length);
            operationLogService.record(cfg, "VI_SAVE", true, System.currentTimeMillis() - begin,
                    "路径 " + target + "（" + res.get("size") + "B）");
            return R.ok(res);
        } catch (Exception e) {
            operationLogService.record(cfg, "VI_SAVE", false, System.currentTimeMillis() - begin, e.getMessage());
            // try 块中的 createTempFile / Files.write 可能抛受检异常 IOException，
            // 不能直接 throw e（方法未声明 throws），统一包装为 RuntimeException 交全局异常处理
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
        }
    }

    /** 基于终端 cwd 解析绝对路径（readlink -f），su 提示噪声取最后一行非空输出 */
    private String resolveAbsolute(SshSession s, ServerConfig cfg, String cwd, String path) {
        StringBuilder sb = new StringBuilder();
        if (ShellUtil.isNotBlank(cwd)) {
            sb.append("cd ").append(ShellUtil.quote(cwd)).append(" && ");
        }
        sb.append("readlink -f -- ").append(ShellUtil.quote(path));
        CommandResult r = s.execPrivileged(cfg, sb.toString());
        if (!r.isSuccess() || ShellUtil.isBlank(r.getOutput())) {
            String err = ShellUtil.isBlank(r.getOutput()) ? "路径解析失败" : r.getOutput().trim();
            throw new IllegalStateException("无法解析文件路径: " + ShellUtil.abbreviate(err, 200));
        }
        return lastNonEmptyLine(r.getOutput());
    }
}
