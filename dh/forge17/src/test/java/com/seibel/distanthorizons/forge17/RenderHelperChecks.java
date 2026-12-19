package com.seibel.distanthorizons.forge17;

import com.seibel.distanthorizons.core.dependencyInjection.ModAccessorInjector;
import com.seibel.distanthorizons.core.wrapperInterfaces.modAccessor.IAngelicaAccessor;

/** Exercise early helper initialization without starting Minecraft or creating a GL context. */
public final class RenderHelperChecks
{
    public static int run()
    {
        if (RenderHelper.angelicaAccessor() != null) throw new AssertionError("Expected no Angelica before registration");
        RenderHelper.renderDeferredLods(); // Must return before touching world or GL state.

        IAngelicaAccessor accessor = new IAngelicaAccessor() {
            public String getModName() { return "angelica"; }
            public java.awt.Color getFogColor() { throw new AssertionError(); }
            public int getDepthTextureId() { throw new AssertionError(); }
            public boolean canDoFadeShader() { return false; }
        };
        ModAccessorInjector.INSTANCE.bind(IAngelicaAccessor.class, accessor);
        try {
            if (RenderHelper.angelicaAccessor() != accessor) throw new AssertionError("Missed late Angelica binding");
            RenderHelper.renderFade(false); // The registered accessor vetoes this pass before GL setup.
        } finally {
            ModAccessorInjector.INSTANCE.unbind(IAngelicaAccessor.class, accessor);
        }
        return 2;
    }
}
