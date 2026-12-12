package client.sin30.patch;

import asm.patchify.annotation.Patch;
import asm.patchify.annotation.Transform;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Proxy transfers reuse the channel and must retain the loader's existing
 * pipeline filters.
 *
 * <p>Targeted by name rather than by {@code Class}: the filter installer lives
 * in the modding platform, not in Minecraft, so it is not on the compile
 * classpath of a loader-agnostic build. {@link Patch#className()} exists
 * precisely for this case.
 *
 * <p>When the platform class is absent the transformer never sees the class and
 * this patch is inert, which is the intended behaviour on a vanilla runtime.
 */
@Patch(className = "net.minecraftforge.network.filters.NetworkFilters")
public final class NetworkFiltersPatch {

    /** Declaring class used for the replacement call; see {@link #addFilterOnce}. */
    private static final String SELF = Type.getInternalName(NetworkFiltersPatch.class);

    private static final String PIPELINE_ADD_BEFORE =
            "(Ljava/lang/String;Ljava/lang/String;Lio/netty/channel/ChannelHandler;)Lio/netty/channel/ChannelPipeline;";

    private static final String REPLACEMENT_DESC =
            "(Lio/netty/channel/ChannelPipeline;Ljava/lang/String;Ljava/lang/String;Lio/netty/channel/ChannelHandler;)Lio/netty/channel/ChannelPipeline;";

    @Transform(method = "lambda$injectIfNecessary$1",
            desc = "(Lnet/minecraft/network/Connection;Lio/netty/channel/ChannelPipeline;Ljava/lang/String;Ljava/util/function/Function;)V")
    public static void transformFilterInstallation(MethodNode method) {
        int sites = 0;
        for (var instruction : method.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call
                    && call.owner.equals("io/netty/channel/ChannelPipeline")
                    && call.name.equals("addBefore")
                    && call.desc.equals(PIPELINE_ADD_BEFORE)) {
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                        SELF, "addFilterOnce", REPLACEMENT_DESC, false));
                sites++;
            }
        }
        if (sites != 1) {
            throw new IllegalStateException("Expected one pipeline filter installation site, got " + sites);
        }
    }

    /**
     * Installs {@code filter} before {@code before} only when a handler of the
     * same {@code name} is not already present.
     *
     * <p>The guard matters because the channel survives a proxy transfer: a
     * second unconditional {@code addBefore} would add a duplicate handler and
     * break the pipeline.
     */
    public static ChannelPipeline addFilterOnce(ChannelPipeline pipeline, String before,
                                                String name, ChannelHandler filter) {
        synchronized (pipeline) {
            if (pipeline.get(name) == null) pipeline.addBefore(before, name, filter);
        }
        return pipeline;
    }
}
