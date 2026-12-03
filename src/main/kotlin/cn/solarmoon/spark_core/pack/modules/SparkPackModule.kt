package cn.solarmoon.spark_core.pack.modules

import cn.solarmoon.spark_core.pack.graph.SparkPackage
import com.google.gson.Gson
import com.google.gson.GsonBuilder

interface SparkPackModule {

    val id: String

    val mode: ReadMode get() = ReadMode.SERVER_TO_CLIENT

    companion object {
        val gson: Gson = GsonBuilder().create()
    }

    fun onInitialize(isClientSide: Boolean) {}

    /**
     * 所有该模块内容开始读取之前调用此方法
     * @param isClientSide 是否为客户端
     * @param fromServer   是否来自服务器
     * @param isClientSide 是否为客户端
     * @param fromServer   数据/调用是否来自服务器
     */
    fun onStart(isClientSide: Boolean, fromServer: Boolean) {}

    /**
     * @param namespace    模块命名空间
     * @param pathSegments 模块目录下的层层递进目录（不含模块名和文件名）（比如 minecraft/animations/player/test.json，此参数则为list["player"]）
     * @param fileName     文件名
     * @param content      文件内容（字节码）
     * @param pack         当前压缩包
     * @param isClientSide 是否为客户端
     * @param fromServer   数据/调用是否来自服务器
     */
    fun read(
        namespace: String, pathSegments: List<String>, fileName: String, content: ByteArray, pack: SparkPackage, isClientSide: Boolean, fromServer: Boolean)

    /**
     * 该模块的全部内容读取完毕后、开始读取下一个模块前调用。
     * 用于校验并发布本模块定义，后续模块可通过常规注册表查询这些定义。
     * Reload 的准备阶段会在工作线程执行此方法；不要在这里调用要求主线程或资源应用阶段的 API。
     *
     * @param isClientSide 是否为客户端
     * @param fromServer   数据/调用是否来自服务器
     */
    fun onFinish(isClientSide: Boolean, fromServer: Boolean) {}

    /**
     * 在内容应用阶段调用。用于需要保持原应用时机的副作用，例如更新 Minecraft 资源或客户端运行时。
     *
     * @param isClientSide 是否为客户端
     * @param fromServer   数据/调用是否来自服务器
     */
    fun onApply(isClientSide: Boolean, fromServer: Boolean) {}

}
