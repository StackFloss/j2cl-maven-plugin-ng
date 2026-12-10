/*
 * Copyright © 2022 j2cl-maven-plugin authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.example;

import elemental2.dom.DomGlobal;
import elemental2.promise.Promise;
import jsinterop.annotations.JsType;

@JsType
public class App {
    public static void main() {
        getData("publicfile.js").then(data -> report(data), err -> report("fail!"));
        getData("metainfresourcesfile.js").then(data -> report(data), err -> report("fail!"));
        getData("ignoredfile.js").then(data -> report("fail!"), err -> report("success, file missing"));
    }
    // Not an alert: the application also starts in the test pages, where an open alert stops the browser.
    private static Promise<Object> report(Object data) {
        DomGlobal.console.log(data);
        return Promise.resolve(data);
    }
    public static Promise<String> getData(String path) {
        return DomGlobal.fetch(path)
                .then(response -> {
                    if (response.ok) {
                        return response.text();
                    }
                    return Promise.reject(response.status + "");
                });
    }
}
