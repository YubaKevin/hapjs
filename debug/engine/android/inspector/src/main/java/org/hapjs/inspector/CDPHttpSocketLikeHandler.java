/*
 * Copyright (c) 2021, the hapjs-platform Project Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.hapjs.inspector;

import static com.facebook.stetho.inspector.ChromeDiscoveryHandler.setSuccessfulResponse;

import android.content.res.Resources;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;
import com.eclipsesource.v8.V8;
import com.eclipsesource.v8.V8Array;
import com.eclipsesource.v8.V8Object;
import java.util.List;
import java.util.Set;
import org.hapjs.component.Component;
import org.hapjs.render.vdom.VDocument;
import org.hapjs.render.vdom.VElement;
import org.hapjs.render.vdom.VGroup;
import com.facebook.stetho.common.android.HandlerUtil;
import com.facebook.stetho.server.SocketLike;
import com.facebook.stetho.server.SocketLikeHandler;
import com.facebook.stetho.server.http.ExactPathMatcher;
import com.facebook.stetho.server.http.HandlerRegistry;
import com.facebook.stetho.server.http.HttpHandler;
import com.facebook.stetho.server.http.HttpStatus;
import com.facebook.stetho.server.http.LightHttpBody;
import com.facebook.stetho.server.http.LightHttpRequest;
import com.facebook.stetho.server.http.LightHttpResponse;
import com.facebook.stetho.server.http.LightHttpServer;
import com.facebook.stetho.server.http.RegexpPathMatcher;
import java.io.IOException;
import java.util.regex.Pattern;
import org.hapjs.common.utils.DisplayUtil;
import org.hapjs.render.DecorLayout;
import org.hapjs.render.Page;
import org.hapjs.render.PageManager;
import org.hapjs.render.RootView;
import org.hapjs.render.jsruntime.JsThread;
import org.hapjs.render.vdom.DocComponent;
import org.hapjs.render.vdom.VDocument;
import org.json.JSONArray;
import org.json.JSONObject;

public class CDPHttpSocketLikeHandler implements SocketLikeHandler {
    public static final String PATH_PAGES = "/pages";
    public static final String PATH_RUNTIME = "/runtime";
    public static final String PATH_SCREEN = "/screen";
    public static final String PATH_ELEMENTS = "/elements";
    private static final String TAG = "CDPSocketHandler";
    private final LightHttpServer mServer;

    public CDPHttpSocketLikeHandler() {
        HandlerRegistry registry = new HandlerRegistry();

        CDPHttpHandler cdpHttpHandler = new CDPHttpHandler();
        registry.register(new ExactPathMatcher(PATH_PAGES), cdpHttpHandler);
        registry.register(new ExactPathMatcher(PATH_RUNTIME), cdpHttpHandler);
        registry.register(new ExactPathMatcher(PATH_SCREEN), cdpHttpHandler);
        registry.register(new ExactPathMatcher(PATH_ELEMENTS), cdpHttpHandler);
        registry.register(
                new RegexpPathMatcher(Pattern.compile("/sourcemap/.*")),
                new SourcemapHttpSocketLikeHandler.SourcemapHttpHandler());

        mServer = new LightHttpServer(registry);
    }

    @Override
    public void onAccepted(SocketLike socket) throws IOException {
        mServer.serve(socket);
    }

    public static class CDPHttpHandler implements HttpHandler {

        @Override
        public boolean handleRequest(
                SocketLike socket, final LightHttpRequest request, final LightHttpResponse response)
                throws IOException {
            String path = request.uri.getPath();
            response.addHeader("Access-Control-Allow-Origin", "*");
            response.addHeader("Access-Control-Allow-Methods", "*");
            response.addHeader("Access-Control-Allow-Headers", "*");
            response.addHeader("Access-Control-Expose-Headers", "*");
            response.addHeader("Access-Control-Max-Age", "3600");

            if ("options".equals(request.method.toLowerCase())) {
                Log.e(TAG, "options handle");
                response.body = LightHttpBody.create("", "text/plain");
                return true;
            }

            Log.d(TAG, "start handling path = " + path);
            try {
                if (PATH_PAGES.equals(path)) {
                    RootView rootView = V8Inspector.getInstance().getRootView();
                    if (rootView != null) {
                        PageManager pageManager = rootView.mPageManager;
                        JSONObject pages = new JSONObject();
                        JSONArray pageArray = new JSONArray();
                        for (Page p : pageManager.getPageInfos()) {
                            JSONObject j = new JSONObject();
                            j.put("pageId", p.getPageId());
                            j.put("name", p.getName());
                            j.put("path", p.getPath());
                            pageArray.put(j);
                        }
                        pages.put("pages", pageArray);
                        setSuccessfulResponse(
                                response,
                                LightHttpBody.create(pages.toString(), "application/json"));
                    } else {
                        Log.e(TAG, "can't get pages.");
                        response.code = HttpStatus.HTTP_INTERNAL_SERVER_ERROR;
                        response.body = LightHttpBody.create("can't find rootview", "text/plain");
                    }
                } else if (PATH_RUNTIME.equals(path)) {
                    RootView rootView = V8Inspector.getInstance().getRootView();
                    if (rootView != null) {
                        final JsThread mJsThread = rootView.getJsThread();
                        Runnable r =
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            V8 v8 = mJsThread.getJsContext().getV8();
                                            // Support both query param "code" and header "message"
                                            String code = request.uri.getQueryParameter("code");
                                            if (code == null || code.isEmpty()) {
                                                code = request.getFirstHeaderValue("message");
                                            }
                                            Log.d(TAG, "runtime code = " + code);
                                            if (code == null || code.isEmpty()) {
                                                setSuccessfulResponse(
                                                        response,
                                                        LightHttpBody.create("{\"error\":\"no code param\"}", "application/json"));
                                                return;
                                            }
                                            // Execute and stringify result
                                            String jsCode = "(function(){try{var __r__=(" + code + ");return JSON.stringify(__r__)}catch(e){return JSON.stringify({error:e.message})}})()";
                                            String result = v8.executeStringScript(jsCode);
                                            Log.d(TAG, "runtime result = " + result);
                                            setSuccessfulResponse(
                                                    response,
                                                    LightHttpBody.create(result, "application/json"));
                                        } catch (Exception e) {
                                            Log.e(TAG, "runtime error", e);
                                            setSuccessfulResponse(
                                                    response,
                                                    LightHttpBody.create("{\"error\":\"" + e.getMessage() + "\"}", "application/json"));
                                        }
                                    }
                                };
                        HandlerUtil.postAndWait(mJsThread.getHandler(), r);

                    } else {
                        Log.e(TAG, "can't get pages.");
                        response.code = HttpStatus.HTTP_INTERNAL_SERVER_ERROR;
                        response.body = LightHttpBody.create("can't find rootview", "text/plain");
                    }
                } else if (PATH_SCREEN.equals(path)) {
                    RootView rootView = V8Inspector.getInstance().getRootView();
                    if (rootView != null) {
                        int designWidth = V8Inspector.getInstance().getHapEngine().getDesignWidth();
                        JSONObject result = new JSONObject();
                        JSONObject screen = new JSONObject();
                        screen.put(
                                "height",
                                DisplayUtil.getDesignPxByWidth(rootView.getHeight(), designWidth)
                                        + "px");
                        screen.put(
                                "width",
                                DisplayUtil.getDesignPxByWidth(rootView.getWidth(), designWidth)
                                        + "px");
                        result.put("screen", screen);
                        VDocument document = rootView.getDocument();
                        if (document != null) {
                            DocComponent component = document.getComponent();
                            if (component != null) {
                                DecorLayout decorLayout = component.getDecorLayout();
                                if (decorLayout != null) {
                                    Rect rect = decorLayout.getContentInsets();
                                    JSONObject contentInsets = new JSONObject();
                                    contentInsets.put(
                                            "left",
                                            DisplayUtil.getDesignPxByWidth(rect.left, designWidth)
                                                    + "px");
                                    contentInsets.put(
                                            "top",
                                            DisplayUtil.getDesignPxByWidth(rect.top, designWidth)
                                                    + "px");
                                    result.put("contentInsets", contentInsets);
                                }
                            }
                        }
                        setSuccessfulResponse(
                                response,
                                LightHttpBody.create(result.toString(), "application/json"));
                    } else {
                        Log.e(TAG, "can't get screen.");
                        response.code = HttpStatus.HTTP_INTERNAL_SERVER_ERROR;
                        response.body = LightHttpBody.create("can't find rootview", "text/plain");
                    }
                } else if (PATH_ELEMENTS.equals(path)) {
                    final RootView rootView = V8Inspector.getInstance().getRootView();
                    if (rootView != null) {
                        // Post to main thread for View access safety
                        final JSONObject[] resultHolder = new JSONObject[1];
                        Runnable r = new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    resultHolder[0] = collectElements(rootView);
                                } catch (Exception e) {
                                    try {
                                        resultHolder[0] = new JSONObject();
                                        resultHolder[0].put("status", "error");
                                        resultHolder[0].put("message", e.getMessage());
                                    } catch (Exception ignored) {}
                                }
                            }
                        };
                        HandlerUtil.postAndWait(rootView.getHandler(), r);
                        setSuccessfulResponse(response,
                                LightHttpBody.create(resultHolder[0].toString(), "application/json"));
                    } else {
                        response.code = HttpStatus.HTTP_INTERNAL_SERVER_ERROR;
                        response.body = LightHttpBody.create(
                                "{\"status\":\"error\",\"code\":1002,\"message\":\"快应用未运行\"}", "application/json");
                    }
                } else {
                    response.code = HttpStatus.HTTP_NOT_IMPLEMENTED;
                    response.reasonPhrase = "Not implemented";
                    response.body =
                            LightHttpBody.create("No support for " + path + "\n", "text/plain");
                }
            } catch (Exception e) {
                response.code = HttpStatus.HTTP_INTERNAL_SERVER_ERROR;
                response.reasonPhrase = "Internal server error";
                response.body = LightHttpBody.create(e.toString() + "\n", "text/plain");
            }

            Log.d(TAG, "done handling path = " + path);
            return true;
        }

        /** Collect clickable elements from VDom tree (must run on main thread) */
        private JSONObject collectElements(RootView rootView) throws Exception {
            JSONObject result = new JSONObject();

            if (!rootView.hasWindowFocus()) {
                result.put("status", "success");
                result.put("code", 0);
                result.put("packageName", "system_dialog");
                result.put("appId", rootView.getPackage());
                result.put("elements", new JSONArray());
                result.put("hasDialog", false);
                result.put("message", "系统弹窗覆盖中");
                return result;
            }

            PageManager pm = rootView.getPageManager();
            if (pm == null) { result.put("status", "error"); result.put("message", "no PageManager"); return result; }

            Page page = pm.getCurrPage();
            if (page == null) { result.put("status", "error"); result.put("message", "no current page"); return result; }

            VDocument doc = page.getCacheDoc();
            if (doc == null) { result.put("status", "error"); result.put("message", "no VDocument"); return result; }

            int screenW = Resources.getSystem().getDisplayMetrics().widthPixels;
            int screenH = Resources.getSystem().getDisplayMetrics().heightPixels;

            JSONArray elements = new JSONArray();
            collectFromVElement(doc, elements, 0, screenW, screenH);

            result.put("status", "success");
            result.put("code", 0);
            result.put("packageName", "org.hapjs.mockup");
            result.put("appId", rootView.getPackage());
            result.put("pagePath", page.getPath());
            result.put("pageName", page.getName());
            result.put("elements", elements);
            result.put("hasDialog", false);
            return result;
        }

        private int collectFromVElement(VElement element, JSONArray result, int index,
                                        int screenW, int screenH) throws Exception {
            Component comp = element.getComponent();
            if (comp != null && comp.getHostView() != null) {
                View view = comp.getHostView();
                boolean clickable = view.isClickable() || hasClickEvent(comp);
                if (view.getVisibility() == View.VISIBLE && clickable) {
                    int[] loc = new int[2];
                    view.getLocationOnScreen(loc);
                    int w = view.getWidth();
                    int h = view.getHeight();
                    if (loc[0] + w > 0 && loc[0] < screenW && loc[1] + h > 0 && loc[1] < screenH) {
                        JSONObject obj = new JSONObject();
                        obj.put("id", String.valueOf(index));
                        obj.put("tag", element.getTagName());
                        obj.put("text", view.getContentDescription() != null ? view.getContentDescription().toString() : "");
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

        private boolean hasClickEvent(Component comp) {
            Set<String> events = comp.getDomEvents();
            return events != null && (events.contains("click") || events.contains("tap"));
        }
    }
}
