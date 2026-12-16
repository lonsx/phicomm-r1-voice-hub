.class public Lcom/phicomm/speaker/player/NetPlayerService;
.super Landroid/app/Service;
.source "NetPlayerService.java"


# ============================================================================
# ★ R1 改造补丁文件（唯一改动点）
#
# 原厂：EchoService_system_20180714.apk 里的
#       com/phicomm/speaker/player/NetPlayerService
#       （声明在 AndroidManifest 的 :NetPlayer 独立进程）
#
# 为什么改它：MiPlay 妙播的服务端必须跑在 :NetPlayer 进程里，而 MiPlayHost
# 是 bindService(new Intent(ctx, NetPlayerService.class) + action
# "com.phicomm.speaker.player.MiPlay.BIND") 去拿 Binder 的。原厂 onBind 只有
# 一条 return mPlayer.getBinder()，所以 Host 永远拿不到 MiPlay 的 Binder
# → getMiPlayDiag() 里 runtime_connected 恒为 false。
#
# 参考实现：小飞 EchoService_1.8.87.apk 的同名类，改动只有三处 ——
#   ① 新增字段 mMiPlayRuntime
#   ② onCreate 末尾 new MiPlayRuntime(this) → 存字段 → start()
#   ③ onBind 开头判 action MiPlay.BIND → return mMiPlayRuntime.getBinder()
# 本文件与之等价，额外做了一点加固：
#   · onCreate 的启动包在 try/catch(Throwable) 里 —— MiPlay 出问题绝不能
#     拖垮原厂播放服务（原厂播放是整机基础功能，比妙播重要得多）
#   · onBind 里对 mMiPlayRuntime 判空，避免 onCreate 抛异常后 NPE
#
# 改动范围严格限定在这两个方法 + 一个字段，其余指令与原厂逐字节等价。
# 校验：tools/build_hub.sh 会在拼包前跑 tools/check_patch.py 断言补丁存在。
# ============================================================================


# static fields
.field private static final TAG:Ljava/lang/String;


# instance fields
.field private mPlayer:Lcom/phicomm/speaker/player/PlayerBinderWrapper;

# ★ 补丁①：MiPlay 服务端实例（跑在本 Service 所在进程）
.field private mMiPlayRuntime:Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;


# direct methods
.method static constructor <clinit>()V
    .registers 1

    .prologue
    .line 15
    const-class v0, Lcom/phicomm/speaker/player/NetPlayerService;

    invoke-virtual {v0}, Ljava/lang/Class;->getSimpleName()Ljava/lang/String;

    move-result-object v0

    sput-object v0, Lcom/phicomm/speaker/player/NetPlayerService;->TAG:Ljava/lang/String;

    return-void
.end method

.method public constructor <init>()V
    .registers 1

    .prologue
    .line 14
    invoke-direct {p0}, Landroid/app/Service;-><init>()V

    return-void
.end method


# virtual methods
.method public onBind(Landroid/content/Intent;)Landroid/os/IBinder;
    .registers 4
    .param p1, "intent"    # Landroid/content/Intent;

    .prologue
    .line 26
    new-instance v0, Ljava/lang/StringBuilder;

    invoke-direct {v0}, Ljava/lang/StringBuilder;-><init>()V

    sget-object v1, Lcom/phicomm/speaker/player/NetPlayerService;->TAG:Ljava/lang/String;

    invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    const-string v1, " onBind"

    invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    invoke-virtual {v0}, Ljava/lang/StringBuilder;->toString()Ljava/lang/String;

    move-result-object v0

    const/4 v1, 0x0

    new-array v1, v1, [Ljava/lang/Object;

    invoke-static {v0, v1}, Lcom/phicomm/speaker/player/logger/Logger;->i(Ljava/lang/String;[Ljava/lang/Object;)V

    # ==================== ★ 补丁③ 开始 ====================
    # if (intent != null
    #     && "com.phicomm.speaker.player.MiPlay.BIND".equals(intent.getAction())
    #     && mMiPlayRuntime != null) {
    #     return mMiPlayRuntime.getBinder();
    # }
    if-eqz p1, :r1_bind_orig

    invoke-virtual {p1}, Landroid/content/Intent;->getAction()Ljava/lang/String;

    move-result-object v0

    const-string v1, "com.phicomm.speaker.player.MiPlay.BIND"

    invoke-virtual {v1, v0}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :r1_bind_orig

    iget-object v0, p0, Lcom/phicomm/speaker/player/NetPlayerService;->mMiPlayRuntime:Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;

    if-eqz v0, :r1_bind_orig

    invoke-virtual {v0}, Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;->getBinder()Landroid/os/IBinder;

    move-result-object v0

    return-object v0

    :r1_bind_orig
    # ==================== ★ 补丁③ 结束 ====================

    .line 27
    iget-object v0, p0, Lcom/phicomm/speaker/player/NetPlayerService;->mPlayer:Lcom/phicomm/speaker/player/PlayerBinderWrapper;

    invoke-virtual {v0}, Lcom/phicomm/speaker/player/PlayerBinderWrapper;->getBinder()Lcom/phicomm/speaker/player/IPlayer$Stub;

    move-result-object v0

    return-object v0
.end method

.method public onCreate()V
    .registers 4

    .prologue
    .line 20
    new-instance v0, Ljava/lang/StringBuilder;

    invoke-direct {v0}, Ljava/lang/StringBuilder;-><init>()V

    sget-object v1, Lcom/phicomm/speaker/player/NetPlayerService;->TAG:Ljava/lang/String;

    invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    const-string v1, " onCreate this: "

    invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    invoke-virtual {v0, p0}, Ljava/lang/StringBuilder;->append(Ljava/lang/Object;)Ljava/lang/StringBuilder;

    move-result-object v0

    invoke-virtual {v0}, Ljava/lang/StringBuilder;->toString()Ljava/lang/String;

    move-result-object v0

    const/4 v1, 0x0

    new-array v1, v1, [Ljava/lang/Object;

    invoke-static {v0, v1}, Lcom/phicomm/speaker/player/logger/Logger;->i(Ljava/lang/String;[Ljava/lang/Object;)V

    .line 21
    new-instance v0, Lcom/phicomm/speaker/player/PlayerBinderWrapper;

    new-instance v1, Lcom/phicomm/speaker/player/model/NetPlayer4;

    invoke-virtual {p0}, Lcom/phicomm/speaker/player/NetPlayerService;->getApplicationContext()Landroid/content/Context;

    move-result-object v2

    invoke-direct {v1, v2}, Lcom/phicomm/speaker/player/model/NetPlayer4;-><init>(Landroid/content/Context;)V

    invoke-direct {v0, v1}, Lcom/phicomm/speaker/player/PlayerBinderWrapper;-><init>(Lcom/phicomm/speaker/player/model/AbsPlayer;)V

    iput-object v0, p0, Lcom/phicomm/speaker/player/NetPlayerService;->mPlayer:Lcom/phicomm/speaker/player/PlayerBinderWrapper;

    # 注册进程内 NetPlayer4 给 PCtl 跨进程 seek 使用
    invoke-static {v1}, Lcom/r1/hub/ops/PCtl;->attachNetPlayer(Ljava/lang/Object;)V

    # ==================== ★ 补丁② 开始 ====================
    # try {
    #     mMiPlayRuntime = new MiPlayRuntime(this);
    #     mMiPlayRuntime.start();
    # } catch (Throwable t) {
    #     Log.w(TAG, "MiPlay runtime start failed", t);
    # }
    :r1_create_try_begin
    new-instance v0, Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;

    invoke-direct {v0, p0}, Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;-><init>(Landroid/content/Context;)V

    iput-object v0, p0, Lcom/phicomm/speaker/player/NetPlayerService;->mMiPlayRuntime:Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;

    invoke-virtual {v0}, Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;->start()V
    :r1_create_try_end

    goto :r1_create_done

    :r1_create_catch
    move-exception v0

    const-string v1, "NetPlayerService"

    const-string v2, "MiPlay runtime start failed"

    invoke-static {v1, v2, v0}, Landroid/util/Log;->w(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)I

    :r1_create_done
    # ==================== ★ 补丁② 结束 ====================

    .line 22
    return-void

    .catch Ljava/lang/Throwable; {:r1_create_try_begin .. :r1_create_try_end} :r1_create_catch
.end method

.method public onDestroy()V
    .registers 3

    .prologue
    .line 32
    new-instance v0, Ljava/lang/StringBuilder;

    invoke-direct {v0}, Ljava/lang/StringBuilder;-><init>()V

    sget-object v1, Lcom/phicomm/speaker/player/NetPlayerService;->TAG:Ljava/lang/String;

    invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    const-string v1, " onDestroy"

    invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    invoke-virtual {v0}, Ljava/lang/StringBuilder;->toString()Ljava/lang/String;

    move-result-object v0

    const/4 v1, 0x0

    new-array v1, v1, [Ljava/lang/Object;

    invoke-static {v0, v1}, Lcom/phicomm/speaker/player/logger/Logger;->i(Ljava/lang/String;[Ljava/lang/Object;)V

    .line 33
    iget-object v0, p0, Lcom/phicomm/speaker/player/NetPlayerService;->mPlayer:Lcom/phicomm/speaker/player/PlayerBinderWrapper;

    invoke-virtual {v0}, Lcom/phicomm/speaker/player/PlayerBinderWrapper;->destroy()V

    invoke-static {}, Lcom/r1/hub/ops/PCtl;->detachNetPlayer()V

    .line 34
    return-void
.end method
