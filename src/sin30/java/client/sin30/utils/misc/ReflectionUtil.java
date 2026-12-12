package client.sin30.utils.misc;

import com.mojang.blaze3d.pipeline.RenderTarget;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongRBTreeMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectLongImmutablePair;
import it.unimi.dsi.fastutil.objects.ObjectLongPair;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.client.Camera;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.Container;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;
import client.sin30.ClientBase;

public final class ReflectionUtil {
    private static final MethodHandles.Lookup lookup = MethodHandles.lookup();
    private static final Object2ObjectMap<String, MethodHandles.Lookup> lookupCache = new Object2ObjectOpenHashMap<>(500);
    private static final Object2ObjectMap<String, Class<?>> classCache = new Object2ObjectOpenHashMap<>(500);
    private static final Object2ObjectMap<String, VarHandle> varHandleCache = new Object2ObjectOpenHashMap<>(1000);
    private static final Object2LongMap<String> offsetCache = new Object2LongRBTreeMap<>();
    private static final Object2ObjectMap<String, ObjectLongPair<Object>> staticFieldCache = new Object2ObjectOpenHashMap<>();
    private static final Unsafe unsafe;
    private static volatile Method cameraSetPosition;
    private static volatile Method cameraSetRotation;

    public static class ReflectionException extends RuntimeException {
        public ReflectionException(Throwable cause) {
            super(cause);
        }
    }

    static {
        Unsafe u;
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            u = (Unsafe) field.get(null);
        } catch (Exception exception) {
            throw new RuntimeException(exception);
        }
        unsafe = u;
    }

    public static int getClassRedefinedCount(Class<?> clazz) {
        if (clazz == null) return 0;
        try {
            Field field = Class.class.getDeclaredField("classRedefinedCount");
            UnsafeUtil.makeAccessible(field);
            return field.getInt(clazz);
        } catch (Throwable throwable) {
            throw new Error(throwable);
        }
    }

    public static void setClassRedefinedCount(Class<?> clazz, int count) {
        if (clazz == null) return;
        try {
            Field field = Class.class.getDeclaredField("classRedefinedCount");
            UnsafeUtil.makeAccessible(field);
            field.setInt(clazz, count);
        } catch (Throwable throwable) {
            throw new Error(throwable);
        }
    }

    public static void incrementClassRedefinedCount(Class<?> clazz, int delta) {
        if (clazz == null) return;
        try {
            Field field = Class.class.getDeclaredField("classRedefinedCount");
            UnsafeUtil.makeAccessible(field);
            field.setInt(clazz, field.getInt(clazz) + delta);
        } catch (Throwable throwable) {
            throw new Error(throwable);
        }
    }

    public static void setJumpDelay(int delay) {
        if (ClientBase.mc == null || ClientBase.mc.player == null) return;
        setJumpDelay(ClientBase.mc.player, delay);
    }

    public static void setJumpDelay(LivingEntity livingEntity, int delay) {
        if (livingEntity == null) return;
        try {
            Field field = findField(livingEntity.getClass(), "noJumpDelay", "f_20954_");
            field.setInt(livingEntity, delay);
        } catch (Exception ex) {
            ClientBase.logger.error("Failed to set noJumpDelay field", ex);
        }
    }

    public static void setRightClickDelay(int delay) {
        if (ClientBase.mc == null) return;
        try {
            Field field = findField(ClientBase.mc.getClass(), "rightClickDelay", "f_91011_");
            field.setInt(ClientBase.mc, delay);
        } catch (Exception ex) {
            ClientBase.logger.error("Failed to set rightClickDelay field", ex);
        }
    }

    




    public static void forceNextRotationPacket() {
        if (ClientBase.mc == null || ClientBase.mc.player == null) return;
        try {
            Field yawLast = findField(ClientBase.mc.player.getClass(), "yRotLast", "f_108598_");
            Field pitchLast = findField(ClientBase.mc.player.getClass(), "xRotLast", "f_108599_");
            yawLast.setFloat(ClientBase.mc.player, Float.NaN);
            pitchLast.setFloat(ClientBase.mc.player, Float.NaN);
        } catch (Exception ex) {
            ClientBase.logger.error("Failed to force next rotation packet", ex);
        }
    }

    public static float getYRot(ServerboundMovePlayerPacket packet) {
        if (ClientBase.mc.gameMode == null) return 0.0f;
        Field field = findField(packet.getClass(), "yRot");
        try {
            return field.getFloat(packet);
        } catch (Exception ex) {
            ClientBase.logger.error("Failed to get yrot field", ex);
            return 0.0f;
        }
    }

    public static float getXRot(ServerboundMovePlayerPacket packet) {
        if (ClientBase.mc.gameMode == null) return 0.0f;
        Field field = findField(packet.getClass(), "xRot");
        try {
            return field.getFloat(packet);
        } catch (Exception ex) {
            ClientBase.logger.error("Failed to get xrot field", ex);
            return 0.0f;
        }
    }

    public static void setYRot(ServerboundMovePlayerPacket packet, float yaw) {
        if (ClientBase.mc.gameMode == null) return;
        Field field = findField(packet.getClass(), "yRot");
        try {
            field.setFloat(packet, yaw);
        } catch (Exception ex) {
            ClientBase.logger.error("Failed to set yrot field", ex);
        }
    }

    public static void setDepthBufferId(RenderTarget renderTarget, int depthBufferId) {
        Field field = findField(renderTarget.getClass(), "depthBufferId");
        try {
            field.setInt(renderTarget, depthBufferId);
        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    public static void setXRot(ServerboundMovePlayerPacket packet, float pitch) {
        if (ClientBase.mc.gameMode == null) return;
        Field field = findField(packet.getClass(), "xRot");
        try {
            field.setFloat(packet, pitch);
        } catch (Exception ex) {
            ClientBase.logger.error("Failed to set xrot field", ex);
        }
    }

    public static Container getBrewingStand(BrewingStandMenu menu) {
        if (menu == null) return null;
        Field field = findField(menu.getClass(), "brewingStand");
        try {
            return (Container) field.get(menu);
        } catch (Exception ex) {
            ex.printStackTrace();
            return null;
        }
    }

    private static Field findField(Class<?> clazz, String... fieldNames) {
        if (clazz == null || fieldNames == null || fieldNames.length == 0) {
            throw new IllegalArgumentException("Class and fieldNames must not be null or empty");
        }
        Exception last = null;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (String name : fieldNames) {
                if (name == null) continue;
                // Translate the source name for the live naming scheme. Names
                // that are already runtime names (a caller passing "f_20954_"
                // as a fallback) are not keys in the mapping table and pass
                // through unchanged, so mixing both spellings in one call stays
                // safe.
                String mapped = client.sin30.asm.Bootstrap.remapField(
                        c.getName().replace('.', '/'), name);
                for (String candidate : mapped.equals(name) ? new String[]{name} : new String[]{mapped, name}) {
                    try {
                        Field field = c.getDeclaredField(candidate);
                        field.setAccessible(true);
                        return field;
                    } catch (Exception e) {
                        last = e;
                    }
                }
            }
        }
        throw new ReflectionException(last);
    }

    /**
     * Builds a JVM method descriptor for a parameter list, so {@code findMethod}
     * can look the method up in the mapping table.
     *
     * <p>Note the descriptor covers parameters only: the return type is
     * irrelevant for resolution, and callers here never know it, so a
     * {@code void} tail is used. Mapping keys are built the same way for the
     * method's own descriptor, which does include the return type — see {@link
     * client.sin30.asm.Bootstrap#remapMethod}, whose table entries carry the
     * full descriptor. To avoid a mismatch this helper is only used as a
     * best-effort hint; the untranslated name is always tried afterwards.
     */
    private static String descriptorOf(Class<?>[] parameterTypes) {
        if (parameterTypes == null || parameterTypes.length == 0) return "()V";
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : parameterTypes) {
            sb.append(descriptorOf(p));
        }
        return sb.append(")V").toString();
    }

    private static String descriptorOf(Class<?> type) {
        if (type == void.class)   return "V";
        if (type == boolean.class) return "Z";
        if (type == byte.class)   return "B";
        if (type == char.class)   return "C";
        if (type == short.class)  return "S";
        if (type == int.class)    return "I";
        if (type == long.class)   return "J";
        if (type == float.class)  return "F";
        if (type == double.class) return "D";
        if (type.isArray())       return "[" + descriptorOf(type.getComponentType());
        return "L" + type.getName().replace('.', '/') + ";";
    }

    private static Method findMethod(Class<?> clazz, Class<?>[] parameterTypes, String... methodNames) {
        if (clazz == null || methodNames == null || methodNames.length == 0) {
            throw new IllegalArgumentException("Class and methodNames must not be null or empty");
        }
        Exception last = null;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (String name : methodNames) {
                if (name == null) continue;
                // Same translation as findField: a caller may pass a readable
                // name, an already-runtime name, or both as fallbacks.
                String mapped = client.sin30.asm.Bootstrap.remapMethod(
                        c.getName().replace('.', '/'), name, descriptorOf(parameterTypes));
                for (String candidate : mapped.equals(name) ? new String[]{name} : new String[]{mapped, name}) {
                    try {
                        Method method = c.getDeclaredMethod(candidate, parameterTypes);
                        method.setAccessible(true);
                        return method;
                    } catch (Exception exception) {
                        last = exception;
                    }
                }
            }
        }
        throw new ReflectionException(last);
    }

    
    public static void setCameraTransform(Camera camera, Vec3 position, float yaw, float pitch) {
        if (camera == null || position == null) return;
        try {
            Method positionMethod = cameraSetPosition;
            if (positionMethod == null) {
                positionMethod = findMethod(Camera.class,
                        new Class<?>[]{double.class, double.class, double.class},
                        getMappedMethodName(Camera.class, "setPosition", "(DDD)V"),
                        "setPosition", "m_90584_");
                cameraSetPosition = positionMethod;
            }
            Method rotationMethod = cameraSetRotation;
            if (rotationMethod == null) {
                rotationMethod = findMethod(Camera.class,
                        new Class<?>[]{float.class, float.class},
                        getMappedMethodName(Camera.class, "setRotation", "(FF)V"),
                        "setRotation", "m_90572_");
                cameraSetRotation = rotationMethod;
            }
            positionMethod.invoke(camera, position.x, position.y, position.z);
            rotationMethod.invoke(camera, yaw, pitch);
        } catch (Throwable throwable) {
            ClientBase.logger.error("Failed to apply Freecam camera transform", throwable);
        }
    }

    public static void setMissTime(int missTime) {
        Field field = findField(ClientBase.mc.getClass(), "missTime", "f_91078_");
        try {
            field.setInt(ClientBase.mc, missTime);
        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    public static String getMappedFieldName(Class<?> clazz, String fieldName) {
        return client.sin30.asm.Bootstrap.remapField(clazz.getName().replace('.', '/'), fieldName);
    }

    public static String getMappedMethodName(Class<?> clazz, String methodName, String descriptor) {
        return client.sin30.asm.Bootstrap.remapMethod(clazz.getName().replace('.', '/'), methodName, descriptor);
    }

    





    private static Field resolveField(Class<?> clazz, String name) throws NoSuchFieldException {
        NoSuchFieldException last = null;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            String srg = client.sin30.asm.Bootstrap.remapField(
                    c.getName().replace('.', '/'), name);
            try {
                return c.getDeclaredField(srg);
            } catch (NoSuchFieldException e) {
                last = e;
            }
            if (!srg.equals(name)) {
                try {
                    return c.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    last = e;
                }
            }
        }
        throw last != null ? last : new NoSuchFieldException(name);
    }

    private static long getFieldOffset(Class<?> clazz, String name) {
        String key = clazz.getName() + "/" + name;
        long offset = offsetCache.getLong(key);
        if (offset != 0L) return offset;
        try {
            offset = unsafe.objectFieldOffset(resolveField(clazz, name));
            offsetCache.put(key, offset);
            return offset;
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    private static ObjectLongPair<Object> getStaticFieldPair(Class<?> clazz, String name) {
        String key = clazz.getName() + "/" + name;
        ObjectLongPair<Object> pair = staticFieldCache.get(key);
        if (pair != null) return pair;
        try {
            Field field = resolveField(clazz, name);
            ObjectLongPair<Object> p = new ObjectLongImmutablePair<>(unsafe.staticFieldBase(field), unsafe.staticFieldOffset(field));
            staticFieldCache.put(key, p);
            return p;
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    public static Object getStaticField(Object object, String name, String className) {
        Class<?> clazz = loadClass(className);
        if (object == null) {
            ObjectLongPair<Object> pair = getStaticFieldPair(clazz, name);
            return unsafe.getObject(pair.first(), pair.secondLong());
        }
        
        try {
            Field field = resolveField(object.getClass(), name);
            field.setAccessible(true);
            return field.get(object);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static void setInstanceField(Object object, Object value, String name, String className) {
        Class<?> clazz = loadClass(className);
        unsafe.putObject(object, getFieldOffset(clazz, name), value);
    }

    public static Object getInstanceField(Object object, String name) {
        if (object == null) return null;
        try {
            Field field = resolveField(object.getClass(), name);
            field.setAccessible(true);
            return field.get(object);
        } catch (Exception exception) {
            throw new RuntimeException(exception);
        }
    }

    public static void setStaticField(Object value, String name, String className) {
        Class<?> clazz = loadClass(className);
        ObjectLongPair<Object> pair = getStaticFieldPair(clazz, name);
        unsafe.putObject(pair.first(), pair.secondLong(), value);
    }

    public static void setFieldValue(Object object, Object value, String name) {
        Class<?> clazz = object.getClass();
        unsafe.putObject(object, getFieldOffset(clazz, name), value);
    }

    public static void setStaticFieldDirect(Object value, String name, String className) {
        setStaticField(value, name, className);
    }

    public static Class<?> loadClass(String name) {
        Class<?> clazz = classCache.get(name);
        if (clazz != null) return clazz;
        try {
            Class<?> c = Class.forName(name.replace("/", "."));
            classCache.put(name, c);
            return c;
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }
}
