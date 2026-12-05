package com.tiktokmod.logger;

import android.app.Activity;
import android.app.Application;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Versão 0.1: SÓ OBSERVA, não bloqueia nada.
 * Grava um log em Download/tiktokmod_log_*.txt para descobrirmos
 * quais classes/métodos representam anúncios e lives no feed.
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final Set<String> PACOTES = new HashSet<>(Arrays.asList(
            "com.zhiliaoapp.musically",      // TikTok (Brasil e maioria dos países)
            "com.ss.android.ugc.trill"));    // TikTok (algumas regiões da Ásia)

    // Chutes de nomes de classes. Se não existirem, o log diz "ausente".
    private static final String[] CANDIDATAS = {
            "com.ss.android.ugc.aweme.feed.model.Aweme",
            "com.ss.android.ugc.aweme.feed.model.FeedItemList",
            "com.ss.android.ugc.aweme.feed.model.AwemeRawAd"
    };

    private static final Pattern CHAVE =
            Pattern.compile("(?i)(ad|live|type|promot|sponsor|commerce|brand)");
    private static final Pattern VIEW_INTERESSANTE =
            Pattern.compile("(?i).*(live|sponsor|promot|\\.ads?\\.|feedad|adview|adcard).*");

    private static boolean iniciado = false;
    private static final Set<String> vistos =
            Collections.synchronizedSet(new HashSet<String>());
    private static final Set<Integer> amostrados =
            Collections.synchronizedSet(new HashSet<Integer>());

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!PACOTES.contains(lp.packageName)) return;
        if (!lp.packageName.equals(lp.processName)) return; // só o processo principal
        final ClassLoader cl = lp.classLoader;
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    iniciar((Context) param.thisObject, cl);
                }
            });
            // plano B, caso o Application.onCreate não dispare o hook
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    iniciar((Context) param.thisObject, cl);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static synchronized void iniciar(Context c, ClassLoader cl) {
        if (iniciado) return;
        iniciado = true;
        try {
            Saida.init(c);
            Saida.w("modulo ativo em " + c.getPackageName());
            try {
                PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
                Saida.w("versao do app: " + pi.versionName);
            } catch (Throwable ignored) {
            }
            hookTelas();
            hookViews();
            for (String nome : CANDIDATAS) sondar(cl, nome);
            Saida.w("hooks instalados; agora role o feed");
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    /** Registra cada tela (Activity) que aparece. Ajuda a achar a tela de lives. */
    private static void hookTelas() {
        XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Saida.w("TELA " + param.thisObject.getClass().getName());
            }
        });
    }

    /** Registra views cujo nome de classe lembra anuncio ou live (uma vez por classe). */
    private static void hookViews() {
        final Set<String> ja = Collections.synchronizedSet(new HashSet<String>());
        XposedHelpers.findAndHookMethod(ViewGroup.class, "addView",
                View.class, int.class, ViewGroup.LayoutParams.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (ja.size() > 300) return;
                            View v = (View) param.args[0];
                            if (v == null) return;
                            String n = v.getClass().getName();
                            if (!VIEW_INTERESSANTE.matcher(n).matches()) return;
                            if (ja.add(n)) {
                                Saida.w("VIEW " + n + " dentro de " + param.thisObject.getClass().getName());
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
    }

    /** Lista os campos da classe e monitora getters boolean/int dela. */
    private static void sondar(ClassLoader cl, String nome) {
        Class<?> k = XposedHelpers.findClassIfExists(nome, cl);
        if (k == null) {
            Saida.w("CLASSE ausente: " + nome);
            return;
        }
        Saida.w("CLASSE encontrada: " + nome);

        StringBuilder sb = new StringBuilder();
        for (Field f : k.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            sb.append(f.getName()).append(':').append(f.getType().getSimpleName()).append(' ');
            if (sb.length() > 3500) break;
        }
        Saida.w("  campos: " + sb);

        List<Method> alvos = new ArrayList<>();
        List<Method> todos = new ArrayList<>();
        for (Method m : k.getDeclaredMethods()) {
            if (m.getParameterTypes().length != 0 || Modifier.isAbstract(m.getModifiers())) continue;
            Class<?> r = m.getReturnType();
            if (r != boolean.class && r != int.class) continue;
            todos.add(m);
            if (CHAVE.matcher(m.getName()).find()) alvos.add(m);
        }
        if (alvos.isEmpty()) alvos = todos; // nomes ofuscados: monitora todos

        int n = 0;
        for (Method m : alvos) {
            if (n >= 80) break;
            hookGetter(m);
            n++;
        }
        Saida.w("  getters monitorados: " + n + " de " + todos.size());
    }

    private static void hookGetter(final Method m) {
        try {
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        String chave = m.getDeclaringClass().getSimpleName()
                                + "." + m.getName() + "=" + param.getResult();
                        if (vistos.size() < 400 && vistos.add(chave)) {
                            Saida.w("GET " + chave + " <- " + chamadores());
                        }
                        amostrar(param.thisObject);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    /** Despeja os campos numéricos/boolean de até 25 objetos (sem textos). */
    private static void amostrar(Object o) {
        if (o == null || amostrados.size() >= 25) return;
        if (!amostrados.add(System.identityHashCode(o))) return;
        StringBuilder sb = new StringBuilder();
        for (Field f : o.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            Class<?> t = f.getType();
            if (!(t == boolean.class || t == int.class || t == long.class
                    || t == short.class || t == byte.class)) continue;
            try {
                f.setAccessible(true);
                sb.append(f.getName()).append('=').append(f.get(o)).append(' ');
            } catch (Throwable ignored) {
            }
            if (sb.length() > 900) break;
        }
        Saida.w("AMOSTRA " + o.getClass().getSimpleName() + ": " + sb);
    }

    private static String chamadores() {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (StackTraceElement e : new Throwable().getStackTrace()) {
            String c = e.getClassName();
            if (c.startsWith("de.robv") || c.startsWith("org.lsposed")
                    || c.startsWith("com.tiktokmod") || c.startsWith("java.lang.reflect")
                    || c.contains("LSPHooker")) continue;
            sb.append(c).append('.').append(e.getMethodName()).append(" > ");
            if (++n >= 5) break;
        }
        return sb.toString();
    }

    /** Grava o log em Download/ via MediaStore (não precisa de permissão extra). */
    private static final class Saida {
        private static final StringBuilder buf = new StringBuilder();
        private static final SimpleDateFormat HORA = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        private static final long MAX = 3L * 1024 * 1024;
        private static Handler handler;
        private static OutputStream os;
        private static long gravado = 0;

        static synchronized void init(Context ctx) {
            if (handler != null) return;
            HandlerThread t = new HandlerThread("tiktokmod-log");
            t.start();
            handler = new Handler(t.getLooper());
            try {
                String nome = "tiktokmod_log_"
                        + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".txt";
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, nome);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) os = ctx.getContentResolver().openOutputStream(uri, "w");
            } catch (Throwable e) {
                XposedBridge.log(e);
            }
            agendar();
        }

        static void w(String s) {
            String linha;
            synchronized (HORA) {
                linha = HORA.format(new Date()) + " " + s + "\n";
            }
            synchronized (buf) {
                if (buf.length() < 300000) buf.append(linha);
            }
            XposedBridge.log("[TikTokMod] " + s);
        }

        private static void agendar() {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    descarregar();
                    handler.postDelayed(this, 2000);
                }
            }, 2000);
        }

        private static void descarregar() {
            String dados;
            synchronized (buf) {
                if (buf.length() == 0) return;
                dados = buf.toString();
                buf.setLength(0);
            }
            if (os == null || gravado > MAX) return;
            try {
                byte[] b = dados.getBytes("UTF-8");
                os.write(b);
                os.flush();
                gravado += b.length;
            } catch (Throwable e) {
                XposedBridge.log(e);
            }
        }
    }
}
