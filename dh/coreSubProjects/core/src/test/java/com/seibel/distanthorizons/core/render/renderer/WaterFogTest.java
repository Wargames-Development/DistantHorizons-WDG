package com.seibel.distanthorizons.core.render.renderer;

import com.seibel.distanthorizons.api.enums.rendering.EDhApiFogFalloff;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiHeightFogMixMode;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeFogRenderEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiFogRenderParam;
import org.junit.Test;

import java.awt.Color;

import static org.junit.Assert.assertEquals;

public class WaterFogTest
{
    @Test
    public void shaderReceivesVanillaAttenuationRegardlessOfLodRadius()
    {
        Color water = new Color(0.02f, 0.02f, 0.2f);
        DhApiBeforeFogRenderEvent.EventParam event = new DhApiBeforeFogRenderEvent.EventParam();
        for (int radius : new int[] { 32, 128, 512 })
        {
            for (float density : new float[] { 0.1f, 0.05f, 0.01f, 0.0f })
            {
                event.update(null, FogRenderParamFactory.waterFog(water, density, radius));
                DhApiFogRenderParam fog = event.getFogRenderParam();
                assertEquals(water, fog.getFogColor());
                assertEquals(EDhApiFogFalloff.EXPONENTIAL, fog.getFarFogFalloff());
                assertEquals(EDhApiHeightFogMixMode.SPHERICAL, fog.getHeightFogMixingMode());
                assertEquals(0.0f, fog.getFarFogStartPercent(), 0.0f);
                assertEquals(1.0f, fog.getFarFogEndPercent(), 0.0f);
                assertEquals(0.0f, fog.getFarFogMinThickness(), 0.0f);
                assertEquals(1.0f, fog.getFarFogMaxThickness(), 0.0f);
                for (double blocks : new double[] { 0, 16, 64, 128 })
                {
                    double normalized = blocks / (radius * 16);
                    assertEquals(Math.exp(-blocks * density),
                        Math.exp(-normalized * fog.getFarFogDensity()), 1e-6);
                }
            }
        }
    }
}
