package com.xm486.pimet.ui;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 容器标签：一个容器 = 一个 WebView Profile（独立 Cookie / Storage / 缓存）。
 *
 * 元数据存 appsDir/containers.json：{"&lt;name&gt;":{"label":"容器 3","color":"#4CAF50","createdAt":0,"keep":false}}
 * 内存为准，写文件走单线程 executor，不在主线程做 IO。
 * ProfileStore / WebViewCompat 只能在主线程调用：apply / cookies / release 请在主线程调用
 * （release 在非主线程调用时自动切到主线程）。
 */
public final class ContainerManager {

    public static final String DEFAULT = "Default";

    private static final String TAG = "ContainerManager";
    private static final Pattern AUTO_NAME = Pattern.compile("^c(\\d+)$");
    private static final Pattern DEFAULT_LABEL = Pattern.compile("^容器\\s*\\d+$");
    private static final String[] COLORS = {
            "#4CAF50", "#2196F3", "#FF9800", "#E91E63", "#9C27B0",
            "#00BCD4", "#F44336", "#795548", "#3F51B5", "#CDDC39", "#009688", "#FFC107"
    };

    private static Boolean supportedCache;

    public static String workerDataDirSuffix(String containerId) {
        String id = (containerId == null || containerId.trim().isEmpty()) ? "default" : containerId.trim();
        return "pw_" + id.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    /** 同步删除子进程 WebView 隔离数据目录（仅在目标子进程已确认退出且位于后台线程时调用）。 */
    public static void deleteWorkerDataDirSync(Context ctx, String containerId) {
        if (ctx == null || containerId == null || containerId.trim().isEmpty()) return;
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final String suffix = workerDataDirSuffix(containerId);
        try {
            java.util.LinkedHashSet<File> roots = new java.util.LinkedHashSet<>();
            File d1 = app.getDataDir();
            if (d1 != null) roots.add(d1);
            android.content.pm.ApplicationInfo ai = app.getApplicationInfo();
            if (ai != null && ai.dataDir != null && !ai.dataDir.isEmpty()) {
                roots.add(new File(ai.dataDir));
            }
            for (File root : roots) {
                deleteRecursively(new File(root, "app_webview_" + suffix));
            }
        } catch (Throwable ex) {
            Log.w(TAG, "deleteWorkerDataDirSync failed: " + containerId, ex);
        }
    }

    /** 安全异步删除子进程 WebView 隔离数据目录（仅在目标子进程已确认退出后调用）。 */
    public static void deleteWorkerDataDir(Context ctx, String containerId) {
        if (ctx == null || containerId == null || containerId.trim().isEmpty()) return;
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        Thread t = new Thread(() -> deleteWorkerDataDirSync(app, containerId), "pimet-del-worker-dir");
        t.setDaemon(true);
        t.start();
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        try {
            if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
                File[] children = f.listFiles();
                if (children != null) {
                    for (File child : children) deleteRecursively(child);
                }
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        } catch (Throwable ignored) {}
    }

    private final File metaFile;
    private volatile Context appContext;
    private volatile java.util.function.Predicate<String> externalInUseCheck;
    private volatile java.util.function.Consumer<String> onReleasedListener;
    private final Object lock = new Object();
    private final Map<String, JSONObject> meta = new HashMap<>();
    /** 容器 → 已 apply 到该容器的 WebView（弱引用，WebView 销毁后自动消失） */
    private final Map<String, Map<WebView, Boolean>> users = new HashMap<>();
    /** 容器 → apply 次数减 release 次数（WebView 未被回收时的兜底计数） */
    private final Map<String, Integer> refs = new HashMap<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pimet-containers");
        t.setDaemon(true);
        return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());
    private int maxSeen;

    public static boolean supported() {
        Boolean c = supportedCache;
        if (c != null) return c;
        boolean s;
        try {
            s = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
        } catch (Throwable t) {
            s = false;
        }
        supportedCache = s;
        return s;
    }

    public ContainerManager(File appsDir) {
        this(null, appsDir);
    }

    public ContainerManager(Context ctx, File appsDir) {
        setAppContext(ctx);
        this.metaFile = new File(appsDir, "containers.json");
        // 文件很小，构造时同步读一次（之后只写）
        try {
            if (metaFile.isFile()) {
                JSONObject o = new JSONObject(new String(Files.readAllBytes(metaFile.toPath()), StandardCharsets.UTF_8));
                for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                    String k = it.next();
                    JSONObject m = o.optJSONObject(k);
                    if (m != null) meta.put(k, m);
                    noteName(k);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取 containers.json 失败", t);
        }
        if (!meta.containsKey(DEFAULT)) meta.put(DEFAULT, makeMeta("共享容器", "#9E9E9E", true));
    }

    public void setAppContext(Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            this.appContext = app != null ? app : ctx;
        }
    }

    public void setExternalInUseCheck(java.util.function.Predicate<String> check) {
        this.externalInUseCheck = check;
    }

    public void setOnReleasedListener(java.util.function.Consumer<String> listener) {
        this.onReleasedListener = listener;
    }

    /** 生成 "c&lt;递增数字&gt;"，分配颜色、中文标签与默认 auto 环境，返回 name。 */
    public String newContainer() {
        return newContainer(null);
    }

    /** 生成 "c&lt;递增数字&gt;"，按 profileSpec（null 时为 auto）固化环境并同步落盘，返回 name。 */
    public String newContainer(Object profileSpec) {
        return newContainer(profileSpec, null, null);
    }

    /** 生成 "c&lt;递增数字&gt;"，可选指定 profileSpec、label 与 keep，返回 name。 */
    public String newContainer(Object profileSpec, String label, Boolean keep) {
        ContainerEnv.Profile envProfile = profileSpec == null
                ? ContainerEnv.createAuto()
                : ContainerEnv.fromSpec(profileSpec, ContainerEnv.createAuto());
        synchronized (lock) {
            if (supported()) {
                try {
                    for (String n : ProfileStore.getInstance().getAllProfileNames()) noteName(n);
                } catch (Throwable ignored) {}
            }
            int n = maxSeen + 1;
            String name = "c" + n;
            while (meta.containsKey(name)) name = "c" + (++n);
            noteName(name);
            String finalLabel = (label != null && !label.trim().isEmpty()) ? label.trim() : ("容器 " + n);
            boolean finalKeep = keep != null && keep.booleanValue();
            JSONObject m = makeMeta(finalLabel, COLORS[(n - 1) % COLORS.length], finalKeep);
            try {
                m.put("profile", ContainerEnv.toJson(envProfile));
            } catch (Exception ignored) {}
            meta.put(name, m);
            saveLocked();
            return name;
        }
    }

    public ContainerEnv.Profile getProfile(String name) {
        if (name == null || name.isEmpty() || DEFAULT.equalsIgnoreCase(name)) return ContainerEnv.NATIVE;
        synchronized (lock) {
            return getProfileLocked(name);
        }
    }

    public ContainerEnv.Profile setProfile(String name, Object profileSpec) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("容器名不能为空");
        }
        String n = name.trim();
        if (DEFAULT.equalsIgnoreCase(n)) {
            ContainerEnv.Profile req = ContainerEnv.fromSpec(profileSpec, ContainerEnv.NATIVE);
            if (req.isIsolated() || req.hasActiveProxy()) {
                throw new IllegalArgumentException("Default 共享容器始终为直连，禁止配置代理，请使用新容器");
            }
            return ContainerEnv.NATIVE;
        }
        synchronized (lock) {
            if (!meta.containsKey(n)) {
                throw new IllegalArgumentException("没有容器 " + n);
            }
            ContainerEnv.Profile cur = getProfileLocked(n);
            ContainerEnv.Profile next = ContainerEnv.fromSpec(profileSpec, cur);
            JSONObject m = meta.get(n);
            try {
                m.put("profile", ContainerEnv.toJson(next));
            } catch (Exception ignored) {}
            saveLocked();
            return next;
        }
    }

    public ContainerEnv.Profile randomizeProfile(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("容器名不能为空");
        }
        String n = name.trim();
        if (DEFAULT.equalsIgnoreCase(n)) {
            throw new IllegalArgumentException("Default 共享容器始终为 native，不可随机化环境");
        }
        synchronized (lock) {
            if (!meta.containsKey(n)) {
                throw new IllegalArgumentException("没有容器 " + n);
            }
            ContainerEnv.Profile cur = getProfileLocked(n);
            ContainerEnv.Profile next = ContainerEnv.randomize(cur);
            JSONObject m = meta.get(n);
            try {
                m.put("profile", ContainerEnv.toJson(next));
            } catch (Exception ignored) {}
            saveLocked();
            return next;
        }
    }

    public boolean isIsolated(String name) {
        return getProfile(name).isIsolated();
    }

    private ContainerEnv.Profile getProfileLocked(String name) {
        if (name == null || name.isEmpty() || DEFAULT.equalsIgnoreCase(name)) return ContainerEnv.NATIVE;
        JSONObject m = meta.get(name);
        if (m == null) return ContainerEnv.NATIVE;
        JSONObject p = m.optJSONObject("profile");
        if (p == null) return ContainerEnv.NATIVE; // 兼容历史旧容器：无 profile 字段视为 native
        return ContainerEnv.fromJson(p);
    }

    /** 在 loadUrl 之前调用：支持多 Profile 时 WebViewCompat.setProfile(wv, name)；不支持时什么都不做。 */
    public void apply(WebView wv, String name) {
        if (wv == null) return;
        String n = name == null || name.isEmpty() ? DEFAULT : name;
        synchronized (lock) {
            if (!meta.containsKey(n)) {
                noteName(n);
                meta.put(n, makeMeta(labelFor(n), colorFor(n), false));
                saveLocked();
            }
            Map<WebView, Boolean> set = users.get(n);
            if (set == null) { set = new WeakHashMap<>(); users.put(n, set); }
            if (set.put(wv, Boolean.TRUE) == null) refs.put(n, refCount(n) + 1);
        }
        if (!supported()) return;
        try {
            ProfileStore.getInstance().getOrCreateProfile(n);
            WebViewCompat.setProfile(wv, n);
        } catch (Throwable t) {
            // WebView 已经加载过内容时 setProfile 会抛 IllegalStateException
            Log.w(TAG, "setProfile(" + n + ") 失败", t);
        }
    }

    /** 该容器的 CookieManager；不支持时返回全局。 */
    public CookieManager cookies(String name) {
        String n = name == null || name.isEmpty() ? DEFAULT : name;
        if (supported()) {
            try {
                Profile p = ProfileStore.getInstance().getOrCreateProfile(n);
                if (p != null) return p.getCookieManager();
            } catch (Throwable t) {
                Log.w(TAG, "取容器 Cookie 失败: " + n, t);
            }
        }
        return CookieManager.getInstance();
    }

    public static boolean isCustomLabel(String label) {
        if (label == null) return false;
        String l = label.trim();
        return !l.isEmpty() && !"共享容器".equals(l) && !DEFAULT_LABEL.matcher(l).matches();
    }

    /**
     * 统一安全保留判定：满足任一条件即 100% 保留，绝不清理：
     * 1. Default 共享容器
     * 2. 打开标签中（openNames 命中 / refCount > 0 / externalInUseCheck 命中）
     * 3. 已固定 keep == true
     * 4. 绑定了有效代理
     * 5. 自定义名称（非空、非"共享容器"、非"容器 N"）
     */
    public boolean isProtectedContainer(String name, JSONObject metaObj, Collection<String> openNames) {
        if (name == null || name.trim().isEmpty()) return false;
        if (DEFAULT.equals(name)) return true;
        if (openNames != null && openNames.contains(name)) return true;
        JSONObject m = metaObj;
        boolean inUse;
        boolean hasProxy;
        synchronized (lock) {
            if (m == null) m = meta.get(name);
            inUse = refCount(name) > 0;
            hasProxy = getProfileLocked(name).hasActiveProxy();
        }
        if (inUse) return true;
        java.util.function.Predicate<String> extCheck = this.externalInUseCheck;
        if (extCheck != null) {
            try {
                if (extCheck.test(name)) return true;
            } catch (Throwable ignored) {}
        }
        if (m != null && m.optBoolean("keep", false)) return true;
        if (hasProxy) return true;
        if (m != null && isCustomLabel(m.optString("label", ""))) return true;
        return false;
    }

    /** 标签关闭时调：未受保护且没有其他标签在用 → 删除 Profile 与元数据；受保护容器永不删除。 */
    public void release(String name) {
        if (name == null || name.isEmpty() || DEFAULT.equals(name)) return;
        JSONObject mSnap;
        synchronized (lock) {
            int c = refCount(name) - 1;
            if (c > 0) { refs.put(name, c); return; }
            refs.remove(name);
            mSnap = meta.get(name);
        }
        if (isProtectedContainer(name, mSnap, null)) return;
        // 关闭标签时 WebView 往往还没 destroy，稍后再删；被占用时重试几次
        main.postDelayed(() -> tryDelete(name, 0), 500);
    }

    private void tryDelete(String name, int attempt) {
        if (name == null || name.isEmpty() || DEFAULT.equals(name)) return;
        JSONObject mSnap;
        synchronized (lock) {
            mSnap = meta.get(name);
        }
        if (isProtectedContainer(name, mSnap, null)) return;
        synchronized (lock) {
            if (refCount(name) > 0) return;          // 期间又被别的标签用上了
            Map<WebView, Boolean> set = users.get(name);
            if (set != null) {
                set.clear();
                users.remove(name);
            }
        }
        boolean done = true;
        if (supported()) {
            try {
                ProfileStore store = ProfileStore.getInstance();
                if (store.getProfile(name) != null) done = store.deleteProfile(name);
            } catch (IllegalStateException inUse) {
                done = false;
            } catch (Throwable t) {
                Log.w(TAG, "删除容器失败: " + name, t);
            }
        }
        if (!done && attempt < 5) {
            main.postDelayed(() -> tryDelete(name, attempt + 1), 2000L * (attempt + 1));
            return;
        }
        synchronized (lock) {
            mSnap = meta.get(name);
        }
        if (isProtectedContainer(name, mSnap, null)) return;
        boolean removed;
        synchronized (lock) {
            if (refCount(name) > 0) return;
            JSONObject cur = meta.get(name);
            if (cur != null && (cur.optBoolean("keep", false)
                    || getProfileLocked(name).hasActiveProxy()
                    || isCustomLabel(cur.optString("label", "")))) {
                return;
            }
            removed = meta.remove(name) != null;
            if (removed) saveLocked();
        }
        if (!done && appContext != null) {
            deleteWorkerDataDir(appContext, name);
        }
        java.util.function.Consumer<String> listener = this.onReleasedListener;
        if (listener != null) {
            try {
                listener.accept(name);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * 安全清理所有未受保护的空容器：删除 containers.json 元数据并尽力清理 WebView profile 与隔离目录。
     * 即使 WebView 数据目录删除偶发报错，只要确认无引用也会移除空壳元数据防止死灰复燃。
     */
    public int pruneEmptyContainers(Collection<String> openNames) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        Map<String, JSONObject> metaSnaps = new HashMap<>();
        synchronized (lock) {
            names.addAll(meta.keySet());
            for (String k : meta.keySet()) metaSnaps.put(k, meta.get(k));
        }
        if (supported() && Looper.myLooper() == Looper.getMainLooper()) {
            try { names.addAll(ProfileStore.getInstance().getAllProfileNames()); } catch (Throwable ignored) {}
        }
        List<String> victims = new ArrayList<>();
        for (String n : names) {
            if (n == null || n.trim().isEmpty() || DEFAULT.equals(n)) continue;
            if (!isProtectedContainer(n, metaSnaps.get(n), openNames)) {
                victims.add(n);
            }
        }
        if (victims.isEmpty()) return 0;

        final List<String> deletedNames = new ArrayList<>();
        final Runnable deleteProfilesTask = () -> {
            if (!supported()) return;
            try {
                ProfileStore store = ProfileStore.getInstance();
                for (String n : victims) {
                    try {
                        if (store.getProfile(n) != null) store.deleteProfile(n);
                    } catch (Throwable t) {
                        Log.w(TAG, "pruneEmptyContainers deleteProfile(" + n + ") 失败", t);
                    }
                }
            } catch (Throwable ignored) {}
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            deleteProfilesTask.run();
        } else {
            main.post(deleteProfilesTask);
        }

        int removedCount = 0;
        synchronized (lock) {
            for (String n : victims) {
                if (DEFAULT.equals(n) || refCount(n) > 0) continue;
                if (openNames != null && openNames.contains(n)) continue;
                JSONObject cur = meta.get(n);
                if (cur != null && (cur.optBoolean("keep", false)
                        || getProfileLocked(n).hasActiveProxy()
                        || isCustomLabel(cur.optString("label", "")))) {
                    continue;
                }
                if (meta.remove(n) != null) {
                    removedCount++;
                    deletedNames.add(n);
                }
            }
            if (removedCount > 0) saveLocked();
        }
        if (appContext != null) {
            final Context app = appContext;
            io.execute(() -> {
                for (String n : victims) {
                    deleteWorkerDataDirSync(app, n);
                }
            });
        }
        java.util.function.Consumer<String> listener = this.onReleasedListener;
        if (listener != null) {
            for (String n : deletedNames) {
                try { listener.accept(n); } catch (Throwable ignored) {}
            }
        }
        return removedCount;
    }

    /**
     * 可选：启动时（还没有任何标签前）在主线程调用，删除上次异常退出遗留的、未保留的自动容器与孤儿子进程目录。
     * openNames 为当前恢复的标签正在用的容器，可为 null。
     */
    public void cleanupOrphans(java.util.Collection<String> openNames) {
        cleanupOrphans(this.appContext, openNames);
    }

    public void cleanupOrphans(Context ctx, java.util.Collection<String> openNames) {
        Context targetCtx = ctx != null ? ctx : this.appContext;
        if (targetCtx != null && this.appContext == null) setAppContext(targetCtx);

        pruneEmptyContainers(openNames);

        java.util.Set<String> protectedWorkerDirs = new java.util.HashSet<>();
        protectedWorkerDirs.add("app_webview_" + workerDataDirSuffix(DEFAULT));
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        Map<String, JSONObject> metaSnaps = new HashMap<>();
        synchronized (lock) {
            names.addAll(meta.keySet());
            for (String k : meta.keySet()) metaSnaps.put(k, meta.get(k));
        }
        if (supported() && Looper.myLooper() == Looper.getMainLooper()) {
            try { names.addAll(ProfileStore.getInstance().getAllProfileNames()); } catch (Throwable ignored) {}
        }
        for (String n : names) {
            if (n == null || n.trim().isEmpty()) continue;
            if (isProtectedContainer(n, metaSnaps.get(n), openNames)) {
                protectedWorkerDirs.add("app_webview_" + workerDataDirSuffix(n));
            }
        }
        if (openNames != null) {
            for (String n : openNames) {
                if (n != null && !n.trim().isEmpty()) {
                    protectedWorkerDirs.add("app_webview_" + workerDataDirSuffix(n));
                }
            }
        }

        if (targetCtx != null) {
            java.util.LinkedHashSet<File> roots = new java.util.LinkedHashSet<>();
            try {
                File d1 = targetCtx.getDataDir();
                if (d1 != null) roots.add(d1);
            } catch (Throwable ignored) {}
            try {
                android.content.pm.ApplicationInfo ai = targetCtx.getApplicationInfo();
                if (ai != null && ai.dataDir != null && !ai.dataDir.isEmpty()) {
                    roots.add(new File(ai.dataDir));
                }
            } catch (Throwable ignored) {}
            final List<File> orphanDirs = new ArrayList<>();
            for (File root : roots) {
                if (root == null || !root.isDirectory()) continue;
                File[] children = root.listFiles();
                if (children == null) continue;
                for (File child : children) {
                    if (child == null || !child.isDirectory()) continue;
                    String dn = child.getName();
                    if (dn.startsWith("app_webview_pw_") && !protectedWorkerDirs.contains(dn)) {
                        orphanDirs.add(child);
                    }
                }
            }
            if (!orphanDirs.isEmpty()) {
                io.execute(() -> {
                    for (File dir : orphanDirs) {
                        try {
                            Log.i(TAG, "cleanupOrphans 删除孤儿代理目录: " + dir.getAbsolutePath());
                            deleteRecursively(dir);
                        } catch (Throwable t) {
                            Log.w(TAG, "cleanupOrphans 删除孤儿代理目录失败: " + dir.getAbsolutePath(), t);
                        }
                    }
                });
            }
        }
    }

    public void setKeep(String name, boolean keep) {
        if (name == null) return;
        synchronized (lock) {
            JSONObject m = ensureMetaLocked(name);
            try { m.put("keep", keep || DEFAULT.equals(name)); } catch (Exception ignored) {}
            saveLocked();
        }
    }

    public void rename(String name, String label) {
        if (name == null || label == null) return;
        String l = label.trim();
        if (l.isEmpty()) return;
        synchronized (lock) {
            JSONObject m = ensureMetaLocked(name);
            try { m.put("label", l); } catch (Exception ignored) {}
            saveLocked();
        }
    }

    /** [{name,label,color,keep,createdAt,tabs:0}]，tabs 由调用方填。Default 在前，其余按编号。 */
    public JSONArray list() {
        synchronized (lock) {
            List<String> names = new ArrayList<>(meta.keySet());
            Collections.sort(names, (a, b) -> {
                if (a.equals(b)) return 0;
                if (DEFAULT.equals(a)) return -1;
                if (DEFAULT.equals(b)) return 1;
                int na = autoNum(a), nb = autoNum(b);
                if (na >= 0 && nb >= 0) return Integer.compare(na, nb);
                if (na >= 0) return -1;
                if (nb >= 0) return 1;
                return a.compareTo(b);
            });
            JSONArray out = new JSONArray();
            for (String n : names) out.put(metaCopyLocked(n));
            return out;
        }
    }

    /** {name,label,color,keep,createdAt,tabs:0}；不存在时返回 null。 */
    public JSONObject meta(String name) {
        if (name == null) return null;
        synchronized (lock) {
            return meta.containsKey(name) ? metaCopyLocked(name) : null;
        }
    }

    // ------------------------------------------------------------------ 内部

    private JSONObject metaCopyLocked(String n) {
        JSONObject m = meta.get(n);
        JSONObject o = new JSONObject();
        try {
            o.put("name", n);
            o.put("label", m.optString("label", labelFor(n)));
            o.put("color", m.optString("color", colorFor(n)));
            o.put("keep", DEFAULT.equals(n) || m.optBoolean("keep", false));
            o.put("createdAt", m.optLong("createdAt", 0));
            o.put("tabs", 0);
            o.put("profile", ContainerEnv.toSummaryJson(getProfileLocked(n)));
        } catch (Exception ignored) {}
        return o;
    }

    private JSONObject ensureMetaLocked(String name) {
        JSONObject m = meta.get(name);
        if (m == null) {
            noteName(name);
            m = makeMeta(labelFor(name), colorFor(name), DEFAULT.equals(name));
            meta.put(name, m);
        }
        return m;
    }

    private int refCount(String n) {
        Integer c = refs.get(n);
        return c == null ? 0 : Math.max(0, c);
    }

    private static JSONObject makeMeta(String label, String color, boolean keep) {
        JSONObject m = new JSONObject();
        try {
            m.put("label", label);
            m.put("color", color);
            m.put("createdAt", System.currentTimeMillis());
            m.put("keep", keep);
        } catch (Exception ignored) {}
        return m;
    }

    private void noteName(String n) {
        int v = autoNum(n);
        if (v > maxSeen) maxSeen = v;
    }

    private static int autoNum(String n) {
        if (n == null) return -1;
        Matcher m = AUTO_NAME.matcher(n);
        if (!m.matches()) return -1;
        try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException e) { return -1; }
    }

    private static String labelFor(String n) {
        if (DEFAULT.equals(n)) return "共享容器";
        int v = autoNum(n);
        return v >= 0 ? "容器 " + v : n;
    }

    private static String colorFor(String n) {
        if (DEFAULT.equals(n)) return "#9E9E9E";
        int v = autoNum(n);
        int i = v > 0 ? (v - 1) : Math.abs(n.hashCode());
        return COLORS[i % COLORS.length];
    }

    /** 持有 lock 时调用：拍快照后在 IO 线程原子写入。 */
    private void saveLocked() {
        JSONObject snap = new JSONObject();
        try {
            for (Map.Entry<String, JSONObject> e : meta.entrySet()) {
                snap.put(e.getKey(), new JSONObject(e.getValue().toString()));
            }
        } catch (Exception ignored) {}
        final String text;
        try { text = snap.toString(2); } catch (Exception e) { return; }
        io.execute(() -> {
            try {
                File dir = metaFile.getParentFile();
                if (dir != null && !dir.isDirectory()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                File tmp = new File(dir, ".containers.json.tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
                if (!tmp.renameTo(metaFile)) {
                    //noinspection ResultOfMethodCallIgnored
                    metaFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    tmp.renameTo(metaFile);
                }
            } catch (Throwable t) {
                Log.w(TAG, "写入 containers.json 失败", t);
            }
        });
    }
}
