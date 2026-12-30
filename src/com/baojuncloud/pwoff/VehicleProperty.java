package com.baojuncloud.pwoff;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * 宝骏云朵（EQ100，LingOS 4.8.2）行人警示开关。
 *
 * 云朵的系统设置应用（com.sgmw.lingos.setting）使用 CarPropertyManager 读写厂商属性：
 *   属性 ID：0x21705074（十进制 561008756），areaId 0，类型 byte[]
 *   读：getProperty(byte[].class, 0x21705074, 0)，第 1 字节 0 = 关，1 = 开
 *   写：setProperty(byte[].class, 0x21705074, 0, new byte[]{1})  开
 *       setProperty(byte[].class, 0x21705074, 0, new byte[]{2})  关
 *
 * 车机上的 android.car 不在公开 SDK 里，这里全部用反射调用。
 * 不同车机固件里 android.car.Car 的 createCar 重载不同，所以不写死签名，
 * 而是遍历所有 createCar 静态方法，按参数类型自动填参后逐个尝试。
 */
final class VehicleProperty {
    private static final String TAG = GuardService.TAG;

    static final int PROP_PEDESTRIAN_WARNING = 0x21705074;
    static final int AREA = 0;

    static final int UNKNOWN = -1;
    static final int OFF = 0;
    static final int ON = 1;

    private static final VehicleProperty INSTANCE = new VehicleProperty();

    private Context appContext;
    private Object car;
    private Object propManager;
    private Method getProperty;
    private Method setProperty;
    private volatile String lastError = "";
    private volatile String apiInfo = "";
    private String createCarUsed = "";

    static VehicleProperty get() {
        return INSTANCE;
    }

    synchronized void setContext(Context context) {
        if (appContext == null && context != null) {
            appContext = context.getApplicationContext();
        }
    }

    String lastError() {
        return lastError;
    }

    /** 诊断用：系统版本、Car.createCar 可用签名、当前连接方式。 */
    String info() {
        return apiInfo;
    }

    private void recordError(String what, Throwable t) {
        Throwable cause = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
        String msg = what + " 失败: " + cause.getClass().getName()
                + (cause.getMessage() != null ? ": " + cause.getMessage() : "");
        lastError = msg;
        Log.w(TAG, msg);
    }

    private static String shortSig(Method m) {
        StringBuilder sb = new StringBuilder("(");
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(ps[i].getSimpleName());
        }
        return sb.append(")").toString();
    }

    private static String describeCar(Class<?> carClass) {
        StringBuilder sb = new StringBuilder();
        sb.append("Android ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")");
        try {
            List<String> names = new ArrayList<>();
            for (Method m : carClass.getMethods()) {
                if ("createCar".equals(m.getName()) && Modifier.isStatic(m.getModifiers())) {
                    names.add(shortSig(m));
                }
            }
            sb.append("\nCar.createCar: ")
                    .append(names.isEmpty() ? "未发现（可能被隐藏 API 拦截）" : String.join(" ", names));
        } catch (Throwable t) {
            sb.append("\nCar.createCar 枚举失败: ").append(t);
        }
        return sb.toString();
    }

    /** Connects to the car service and resolves CarPropertyManager if not done yet. */
    synchronized boolean ensureReady() {
        if (propManager != null) {
            return true;
        }
        if (appContext == null) {
            lastError = "context is null";
            return false;
        }
        try {
            Class<?> carClass = Class.forName("android.car.Car");
            String baseInfo = describeCar(carClass);
            if (car == null) {
                car = createCar(carClass);
                apiInfo = baseInfo + "\ncreateCar: " + createCarUsed;
            } else {
                apiInfo = baseInfo;
            }
            try {
                Object connected = carClass.getMethod("isConnected").invoke(car);
                if (Boolean.FALSE.equals(connected)) {
                    carClass.getMethod("connect").invoke(car);
                }
            } catch (Throwable ignored) {
                // 老版本没有 isConnected/connect 时忽略，直接拿 Manager
            }
            Object mgr;
            try {
                mgr = carClass.getMethod("getCarManager", String.class).invoke(car, "property");
            } catch (NoSuchMethodException e) {
                Method cm = carClass.getMethod("getCarManager", Class.class);
                Class<?> cpm = Class.forName("android.car.hardware.property.CarPropertyManager");
                mgr = cm.invoke(car, cpm);
            }
            if (mgr == null) {
                lastError = "CarPropertyManager 为空（车机服务未连接）";
                Log.w(TAG, lastError);
                apiInfo = apiInfo + "\ngetCarManager: 返回 null";
                return false;
            }
            Method gp = mgr.getClass().getMethod("getProperty", Class.class, int.class, int.class);
            Method sp = mgr.getClass().getMethod("setProperty", Class.class, int.class, int.class, Object.class);
            propManager = mgr;
            getProperty = gp;
            setProperty = sp;
            lastError = "";
            apiInfo = apiInfo + "\nCarPropertyManager: OK";
            Log.i(TAG, "CarPropertyManager ready: " + mgr.getClass().getName());
            return true;
        } catch (Throwable t) {
            recordError("连接车机服务", t);
            car = null;
            propManager = null;
            if (apiInfo.isEmpty()) {
                apiInfo = "Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")";
            }
            apiInfo = apiInfo + "\n连接失败: " + lastError;
            return false;
        }
    }

    private Object createCar(Class<?> carClass) throws Exception {
        Throwable last = null;
        List<Method> candidates = new ArrayList<>();
        for (Method m : carClass.getMethods()) {
            if ("createCar".equals(m.getName()) && Modifier.isStatic(m.getModifiers())
                    && carClass.isAssignableFrom(m.getReturnType())) {
                candidates.add(m);
            }
        }
        for (Method m : candidates) {
            Class<?>[] ps = m.getParameterTypes();
            Object[] args = new Object[ps.length];
            boolean usable = true;
            for (int i = 0; i < ps.length; i++) {
                Class<?> p = ps[i];
                if (p == Context.class) {
                    args[i] = appContext;
                } else if (p == Handler.class) {
                    args[i] = new Handler(Looper.getMainLooper());
                } else if (p == long.class || p == Long.class) {
                    args[i] = 2000L;
                } else if (p == ServiceConnection.class) {
                    args[i] = dummyConnection();
                } else if (p.getName().contains("CarServiceLifecycleListener")) {
                    args[i] = newLifecycleListenerProxy(p);
                } else {
                    usable = false;
                    break;
                }
            }
            if (!usable) {
                continue;
            }
            try {
                Object result = m.invoke(null, args);
                if (result != null) {
                    createCarUsed = shortSig(m);
                    Log.i(TAG, "createCar via " + createCarUsed);
                    return result;
                }
            } catch (Throwable t) {
                Throwable cause = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
                last = cause;
                Log.w(TAG, "createCar via " + shortSig(m) + " failed: " + cause);
            }
        }
        String msg = "没有可用的 Car.createCar 方法（" + apiInfo + "）";
        if (last != null) {
            msg += "；最后错误: " + last;
        }
        throw new NoSuchMethodException(msg);
    }

    private ServiceConnection dummyConnection() {
        return new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };
    }

    private static Object newLifecycleListenerProxy(Class<?> iface) {
        return Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            }
        });
    }

    /** @return ON, OFF or UNKNOWN */
    synchronized int read() {
        if (!ensureReady()) {
            return UNKNOWN;
        }
        try {
            Object value = getProperty.invoke(propManager, byte[].class, PROP_PEDESTRIAN_WARNING, AREA);
            if (value == null) {
                return UNKNOWN;
            }
            Object raw = value.getClass().getMethod("getValue").invoke(value);
            if (!(raw instanceof byte[])) {
                return UNKNOWN;
            }
            byte[] bytes = (byte[]) raw;
            if (bytes.length < 1) {
                return UNKNOWN;
            }
            if (bytes[0] == 0) {
                return OFF;
            }
            if (bytes[0] == 1) {
                return ON;
            }
            return UNKNOWN;
        } catch (Throwable t) {
            recordError("读取行人警示状态", t);
            return UNKNOWN;
        }
    }

    synchronized boolean write(boolean on) {
        if (!ensureReady()) {
            return false;
        }
        try {
            setProperty.invoke(propManager, byte[].class, PROP_PEDESTRIAN_WARNING, AREA,
                    new byte[]{(byte) (on ? 1 : 2)});
            Log.i(TAG, "setPedestrianWarning(" + (on ? "ON" : "OFF") + ") sent");
            return true;
        } catch (Throwable t) {
            recordError(on ? "打开行人警示" : "关闭行人警示", t);
            return false;
        }
    }
}
