package com.example.deploy.controller;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.deploy.model.R;
import com.example.deploy.model.ServerConfig;
import com.example.deploy.service.DynamicCodeStore;
import com.example.deploy.service.OperationLogService;
import com.example.deploy.store.DeployTargetStore;
import com.example.deploy.store.ServerConfigStore;
import com.example.deploy.store.ServerGroupStore;

/**
 * 服务器文件夹（分组）管理接口：文件夹是一组名称，服务器通过 group 字段引用。
 */
@RestController
@RequestMapping("/api/server-groups")
public class ServerGroupController {

    private final ServerGroupStore groupStore;
    private final ServerConfigStore serverStore;
    private final DeployTargetStore targetStore;
    private final DynamicCodeStore dynamicCodeStore;
    private final OperationLogService operationLogService;

    public ServerGroupController(ServerGroupStore groupStore, ServerConfigStore serverStore,
                                 DeployTargetStore targetStore, DynamicCodeStore dynamicCodeStore,
                                 OperationLogService operationLogService) {
        this.groupStore = groupStore;
        this.serverStore = serverStore;
        this.targetStore = targetStore;
        this.dynamicCodeStore = dynamicCodeStore;
        this.operationLogService = operationLogService;
    }

    @GetMapping
    public R<List<String>> list() {
        return R.ok(groupStore.list());
    }

    /** 新建文件夹 */
    @PostMapping
    public R<List<String>> add(@RequestBody Map<String, String> body) {
        groupStore.add(body.get("name"));
        return R.ok(groupStore.list());
    }

    /** 重命名文件夹，并同步更新引用该文件夹的服务器 */
    @RequestMapping(value = "/rename", method = {RequestMethod.PUT, RequestMethod.POST})
    public R<List<String>> rename(@RequestBody Map<String, String> body) {
        String oldName = body.get("oldName");
        String newName = body.get("newName");
        groupStore.rename(oldName, newName);
        serverStore.renameGroup(oldName, newName);
        return R.ok(groupStore.list());
    }

    /** 拖拽排序：按传入的文件夹名称顺序重排（未出现的文件夹保持原顺序追加在末尾） */
    @RequestMapping(value = "/reorder", method = {RequestMethod.PUT, RequestMethod.POST})
    public R<List<String>> reorder(@RequestBody Map<String, List<String>> body) {
        return R.ok(groupStore.reorder(body == null ? null : body.get("names")));
    }

    /**
     * 删除文件夹。
     *
     * @param deleteServers true 时连同其下服务器一起删除（含各自的发布配置与动态码缓存），
     *                      这是页面的默认行为；false 时保留服务器，仅把它们变为「未分组」
     */
    @DeleteMapping("/{name}")
    public R<List<String>> delete(@PathVariable("name") String name,
                                  @RequestParam(value = "deleteServers", defaultValue = "false") boolean deleteServers) {
        String groupName = name == null ? "" : name.trim();
        List<ServerConfig> inGroup = new ArrayList<ServerConfig>();
        if (deleteServers) {
            for (ServerConfig c : serverStore.listRaw()) {
                if (c.getGroup() != null && c.getGroup().trim().equals(groupName)) {
                    inGroup.add(c);
                }
            }
            for (ServerConfig c : inGroup) {
                serverStore.delete(c.getId());
                dynamicCodeStore.clear(c.getId());
                // 级联删除该服务器下的全部发布配置
                targetStore.deleteByServer(c.getId());
            }
        } else {
            serverStore.clearGroup(name);
        }
        groupStore.delete(name);
        if (!inGroup.isEmpty()) {
            operationLogService.record(null, "GROUP_DELETE", true, 0L,
                    "删除文件夹「" + groupName + "」及其下 " + inGroup.size() + " 台服务器");
        }
        return R.ok(groupStore.list());
    }
}
