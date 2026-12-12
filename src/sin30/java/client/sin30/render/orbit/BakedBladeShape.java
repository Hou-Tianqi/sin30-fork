package client.sin30.render.orbit;

import client.sin30.render.orbit.OrbitMotion.Point;
import client.sin30.utils.misc.PlatformApi;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;

/** Read the same baked item passes as the first-person item renderer. */
public final class BakedBladeShape {
    private BakedBladeShape() {}

    public static BladeOrbit measure(BakedModel model, ItemStack stack) {
        if (model.isCustomRenderer()) return BladeOrbit.GENERATED;
        List<Point[]> silhouette = new ArrayList<>(), caps = new ArrayList<>();
        RandomSource random = RandomSource.create(42);
        for (BakedModel pass : PlatformApi.renderPasses(model, stack)) {
            for (Direction face : Direction.values()) {
                random.setSeed(42);
                collect(pass.getQuads(null, face, random), silhouette, caps);
            }
            random.setSeed(42);
            collect(pass.getQuads(null, null, random), silhouette, caps);
        }
        // Generated sprites have two full-size alpha-cutout faces. Their narrow side quads follow
        // the opaque outline. A genuine model without those side faces still has usable geometry.
        return BladeOrbit.fit(silhouette.isEmpty() ? caps : silhouette);
    }

    private static void collect(List<BakedQuad> quads, List<Point[]> outline, List<Point[]> caps) {
        for (BakedQuad quad : quads) {
            int[] data = quad.getVertices();
            int stride = data.length / 4;
            if (stride < 3 || stride * 4 != data.length) continue;
            Point[] face = new Point[4];
            boolean spriteCap = true;
            for (int i = 0; i < face.length; i++) {
                int index = i * stride;
                double x = Float.intBitsToFloat(data[index]) - .5;
                double y = Float.intBitsToFloat(data[index + 1]) - .5;
                double z = Float.intBitsToFloat(data[index + 2]) - .5;
                face[i] = new Point(x, y, z);
                spriteCap &= Math.abs(Math.abs(x) - .5) < 1e-5 && Math.abs(Math.abs(y) - .5) < 1e-5
                        && Math.abs(Math.abs(z) - 1.0 / 32) < 1e-5 && Math.abs(z - face[0].z()) < 1e-5;
            }
            (spriteCap ? caps : outline).add(face);
        }
    }
}
