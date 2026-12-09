package watch.app;

import elemental2.dom.DomGlobal;
import org.treblereel.j2cl.processors.annotations.GWT3EntryPoint;
import watch.lib.Greeter;

public class Main {

    @GWT3EntryPoint
    public void onLoad() {
        DomGlobal.console.log("first-app-v1 " + new Greeter().hello());
    }
}
