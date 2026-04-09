/*
 * Copyright (c) 2024, the hapjs-platform Project Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.hapjs.runtime.inspect;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.Resources;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;

import org.hapjs.component.Component;
import org.hapjs.model.AppInfo;
import org.hapjs.render.Page;
import org.hapjs.render.PageManager;
import org.hapjs.render.RootView;
import org.hapjs.render.vdom.VDocument;
import org.hapjs.render.vdom.VElement;
import org.hapjs.render.vdom.VGroup;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * ContentProvider that exposes quick app page elements to external apps (e.g., sandbox app).
 *
 * Supported methods via call():
 * - getElements: returns clickable elements of the current page
 * - getPages: returns the page stack (routes)
 * - getCurrentPage: returns current page info
 * - getScreenInfo: returns screen dimensions
 */
public class ElementInspectorProvider extends ContentProvider {

    private static final String TAG = "ElementInspector";
    private static final long TIMEOUT_MS = 5000;

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (method == null) {
            return errorBundle("method is null", 9999);
        }
        switch (method) {
            case "getElements":
                return handleGetElements(arg);
            case "getPages":
                return handleGetPages();
            case "getCurrentPage":
                return handleGetCurrentPage();
            case "getScreenInfo":
                return handleGetScreenInfo();
            default:
                return errorBundle("未知方法: " + method, 9999);
        }
    }

    // region getElements

    private Bundle handleGetElements(String pageId) {
        RootView rootView = getRootViewSafe();
        if (rootView == null) {
            return errorBundle("快应用未运行", 1002);
        }

        CountDownLatch latch = new CountDownLatch(1);
        final Bundle[] result = new Bundle[1];

        android.util.Log.d("ElementInspector", "posting to rootView handler, rootView=" + rootView);
        rootView.post(() -> {
            android.util.Log.d("ElementInspector", "post executed on main thread");
            try {
                result[0] = doCollectElements(rootView, pageId);
                android.util.Log.d("ElementInspector", "doCollectElements done, status=" + result[0].getString("status"));
            } catch (Exception e) {
                android.util.Log.e("ElementInspector", "doCollectElements error", e);
                result[0] = errorBundle("采集异常: " + e.getMessage(), 9999);
            }
            latch.countDown();
        });

        try {
            if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return errorBundle("主线程响应超时", 1003);
            }
        } catch (InterruptedException e) {
            return errorBundle("等待被中断", 1003);
        }
        return result[0];
    }

    private Bundle doCollectElements(RootView rootView, String pageId) throws JSONException {
        // #13 System dialog detection: 仅记录状态，不阻断元素采集
        boolean hasSystemDialog = !rootView.hasWindowFocus();
        if (hasSystemDialog) {
            android.util.Log.d("ElementInspector", "窗口无焦点（可能有系统弹窗），继续采集元素");
        }

        PageManager pm = rootView.getPageManager();
        if (pm == null) {
            return errorBundle("PageManager 不可用", 1002);
        }

        Page page = pm.getCurrPage();
        if (page == null) {
            return errorBundle("当前无页面", 1002);
        }

        VDocument doc = page.getCacheDoc();
        if (doc == null) {
            return errorBundle("VDocument 为空", 1002);
        }

        int screenW = Resources.getSystem().getDisplayMetrics().widthPixels;
        int screenH = Resources.getSystem().getDisplayMetrics().heightPixels;

        // #16 Internal dialog detection
        boolean hasDialog = detectInternalDialog(doc, screenW, screenH);

        JSONArray elements = new JSONArray();
        collectFromVElement(doc, elements, 0, screenW, screenH);

        Bundle bundle = new Bundle();
        bundle.putString("status", "success");
        bundle.putInt("code", 0);
        bundle.putString("packageName", "org.hapjs.mockup");
        // 尝试从 AppInfo 获取最新的包名（跳转到新快应用时会更新）
        String appId = rootView.getPackage();
        try {
            org.hapjs.runtime.HapEngine engine = org.hapjs.runtime.HapEngine.getInstance(appId);
            if (engine != null && engine.getApplicationContext() != null) {
                AppInfo appInfo = engine.getApplicationContext().getAppInfo();
                if (appInfo != null && appInfo.getPackage() != null) {
                    appId = appInfo.getPackage();
                }
            }
        } catch (Exception e) {
            // fallback to rootView.getPackage()
        }
        bundle.putString("appId", appId);
        bundle.putString("pagePath", page.getPath());
        bundle.putString("pageName", page.getName());
        bundle.putString("elements", elements.toString());
        bundle.putBoolean("hasDialog", hasDialog);
        return bundle;
    }

    private int collectFromVElement(VElement element, JSONArray result, int index,
                                    int screenW, int screenH) throws JSONException {
        Component comp = element.getComponent();
        if (comp != null && comp.getHostView() != null) {
            View view = comp.getHostView();
            // #17 Check both View.isClickable() and DOM event registration
            boolean clickable = view.isClickable() || hasClickEvent(comp);
            if (view.getVisibility() == View.VISIBLE && clickable) {
                int[] loc = new int[2];
                view.getLocationOnScreen(loc);
                int w = view.getWidth();
                int h = view.getHeight();

                // #14 Filter off-screen elements
                if (loc[0] + w > 0 && loc[0] < screenW
                        && loc[1] + h > 0 && loc[1] < screenH) {
                    JSONObject obj = new JSONObject();
                    obj.put("id", String.valueOf(index));
                    obj.put("tag", element.getTagName());
                    obj.put("text", getElementText(comp, view));

                    JSONObject bounds = new JSONObject();
                    bounds.put("left", Math.max(0, loc[0]));
                    bounds.put("top", Math.max(0, loc[1]));
                    bounds.put("right", Math.min(screenW, loc[0] + w));
                    bounds.put("bottom", Math.min(screenH, loc[1] + h));
                    obj.put("bounds", bounds);
                    obj.put("clickable", true);

                    result.put(obj);
                    index++;
                }
            }
        }

        if (element instanceof VGroup) {
            List<VElement> children = ((VGroup) element).getChildren();
            for (VElement child : children) {
                index = collectFromVElement(child, result, index, screenW, screenH);
            }
        }
        return index;
    }

    // #17 Check if component has click/tap event registered in DOM
    private boolean hasClickEvent(Component comp) {
        Set<String> events = comp.getDomEvents();
        return events != null && (events.contains("click") || events.contains("tap"));
    }

    // #16 Detect internal dialog (full-screen semi-transparent overlay)
    private boolean detectInternalDialog(VDocument doc, int screenW, int screenH) {
        List<VElement> children = doc.getChildren();
        for (int i = children.size() - 1; i >= 0; i--) {
            VElement child = children.get(i);
            Component comp = child.getComponent();
            if (comp == null || comp.getHostView() == null) continue;
            View view = comp.getHostView();
            int w = view.getWidth();
            int h = view.getHeight();
            if ((long) w * h > (long) screenW * screenH * 8 / 10
                    && view.getAlpha() < 1.0f) {
                return true;
            }
        }
        return false;
    }

    private String getElementText(Component comp, View view) {
        // Try getting text from component attributes first
        Object textAttr = comp.getAttrsDomData() != null
                ? comp.getAttrsDomData().get("value")
                : null;
        if (textAttr != null) {
            return textAttr.toString();
        }
        // Fallback: try content description
        if (view.getContentDescription() != null) {
            return view.getContentDescription().toString();
        }
        return "";
    }

    // endregion

    // region getPages

    private Bundle handleGetPages() {
        RootView rootView = getRootViewSafe();
        if (rootView == null) {
            return errorBundle("快应用未运行", 1002);
        }

        CountDownLatch latch = new CountDownLatch(1);
        final Bundle[] result = new Bundle[1];

        rootView.post(() -> {
            try {
                PageManager pm = rootView.getPageManager();
                if (pm == null) {
                    result[0] = errorBundle("PageManager 不可用", 1002);
                    latch.countDown();
                    return;
                }
                JSONArray pages = new JSONArray();
                List<Page> pageInfos = pm.getPageInfos();
                for (Page p : pageInfos) {
                    JSONObject obj = new JSONObject();
                    obj.put("name", p.getName());
                    obj.put("path", p.getPath());
                    pages.put(obj);
                }
                Bundle b = new Bundle();
                b.putString("status", "success");
                b.putString("pages", pages.toString());
                result[0] = b;
            } catch (Exception e) {
                result[0] = errorBundle("获取页面列表异常: " + e.getMessage(), 9999);
            }
            latch.countDown();
        });

        try {
            if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return errorBundle("主线程响应超时", 1003);
            }
        } catch (InterruptedException e) {
            return errorBundle("等待被中断", 1003);
        }
        return result[0];
    }

    // endregion

    // region getCurrentPage

    private Bundle handleGetCurrentPage() {
        RootView rootView = getRootViewSafe();
        if (rootView == null) {
            return errorBundle("快应用未运行", 1002);
        }

        CountDownLatch latch = new CountDownLatch(1);
        final Bundle[] result = new Bundle[1];

        rootView.post(() -> {
            try {
                PageManager pm = rootView.getPageManager();
                if (pm == null || pm.getCurrPage() == null) {
                    result[0] = errorBundle("当前无页面", 1002);
                    latch.countDown();
                    return;
                }
                Page page = pm.getCurrPage();
                JSONObject obj = new JSONObject();
                obj.put("name", page.getName());
                obj.put("path", page.getPath());
                obj.put("packageName", "org.hapjs.mockup");
                obj.put("appId", rootView.getPackage());

                Bundle b = new Bundle();
                b.putString("status", "success");
                b.putString("page", obj.toString());
                result[0] = b;
            } catch (Exception e) {
                result[0] = errorBundle("获取当前页面异常: " + e.getMessage(), 9999);
            }
            latch.countDown();
        });

        try {
            if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return errorBundle("主线程响应超时", 1003);
            }
        } catch (InterruptedException e) {
            return errorBundle("等待被中断", 1003);
        }
        return result[0];
    }

    // endregion

    // region getScreenInfo

    private Bundle handleGetScreenInfo() {
        int screenW = Resources.getSystem().getDisplayMetrics().widthPixels;
        int screenH = Resources.getSystem().getDisplayMetrics().heightPixels;

        Bundle bundle = new Bundle();
        bundle.putString("status", "success");
        bundle.putInt("width", screenW);
        bundle.putInt("height", screenH);
        return bundle;
    }

    // endregion

    // region helpers

    private RootView getRootViewSafe() {
        try {
            InspectorProvider provider = InspectorManager.getInspector();
            android.util.Log.d("ElementInspector", "provider class: " + provider.getClass().getName());
            View view = provider.getRootView();
            android.util.Log.d("ElementInspector", "getRootView: " + (view != null ? view.getClass().getName() : "null"));
            return view instanceof RootView ? (RootView) view : null;
        } catch (Exception e) {
            android.util.Log.e("ElementInspector", "getRootViewSafe error", e);
            return null;
        }
    }

    private Bundle errorBundle(String message, int code) {
        Bundle b = new Bundle();
        b.putString("status", "error");
        b.putInt("code", code);
        b.putString("message", message);
        return b;
    }

    // endregion

    // region Required ContentProvider overrides (unused)

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }

    // endregion
}
