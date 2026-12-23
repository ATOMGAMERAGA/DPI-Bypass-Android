/*
 * Mercek ve kenar ışığı gölgelendiricileri Kyant0/backdrop v2.0.0'dan alındı
 * (github.com/Kyant0/backdrop, © 2025 Kyant0, Apache License 2.0); tek köşe
 * yarıçaplı hap biçimi için sadeleştirildi.
 */
package net.atom.dpibypass.ui.design

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.PI

/** Işığı gerçekten büken cam (AGSL) var mı? Android 13+. */
internal val supportsLens: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

private const val ROUNDED_RECT = """
float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}"""

private const val REFRACTION = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
$ROUNDED_RECT

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centered = (coord + offset) - halfSize;
    float radius = min(halfSize.x, halfSize.y);

    float sd = sdRoundedRect(centered, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 + sd / refractionHeight) * -refractionAmount;
    float2 grad = gradSdRoundedRect(centered, halfSize, radius);
    if (depthEffect > 0.0) {
        grad = normalize(grad + depthEffect * normalize(centered));
    }
    float2 refracted = coord + d * grad;
    float2 dispersed = d * grad * ((centered.x * centered.y) / (halfSize.x * halfSize.y));

    half4 red = content.eval(refracted + dispersed);
    half4 orange = content.eval(refracted + dispersed * (2.0 / 3.0));
    half4 yellow = content.eval(refracted + dispersed * (1.0 / 3.0));
    half4 green = content.eval(refracted);
    half4 cyan = content.eval(refracted - dispersed * (1.0 / 3.0));
    half4 blue = content.eval(refracted - dispersed * (2.0 / 3.0));
    half4 purple = content.eval(refracted - dispersed);
    return half4(
        (red.r + orange.r + yellow.r) / 3.5 + purple.r / 7.0,
        orange.g / 7.0 + (yellow.g + green.g + cyan.g) / 3.5,
        (cyan.b + blue.b + purple.b) / 3.0,
        (red.a + orange.a + yellow.a + green.a + cyan.a + blue.a + purple.a) / 7.0);
}"""

private const val RIM = """
uniform float2 size;
uniform float angle;
layout(color) uniform half4 color;
$ROUNDED_RECT

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 grad = gradSdRoundedRect(coord - halfSize, halfSize, min(halfSize.x, halfSize.y));
    return color * abs(dot(grad, float2(cos(angle), sin(angle))));
}"""

/**
 * Hap biçimli mercek: kenara yaklaştıkça ışığı daha çok büker ve renklerine ayırır.
 * [size] hapın boyu, [padding] kaydın her yönde taşan payı; hepsi px.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class PillLens {
    private val shader = RuntimeShader(REFRACTION)

    fun effect(size: Size, padding: Float, height: Float, amount: Float, depth: Boolean): RenderEffect {
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("offset", -padding, -padding)
        shader.setFloatUniform("refractionHeight", height)
        shader.setFloatUniform("refractionAmount", amount)
        shader.setFloatUniform("depthEffect", if (depth) 1f else 0f)
        return RenderEffect.createRuntimeShaderEffect(shader, "content")
    }
}

/** Bulanıklık + doygunluk. */
@RequiresApi(Build.VERSION_CODES.S)
internal fun frost(radius: Float, saturation: Float): RenderEffect = RenderEffect.createColorFilterEffect(
    ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(saturation) }),
    RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
)

/** Cam kenarına 45°'den vuran ışık. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class PillRim {
    private val shader = RuntimeShader(RIM)

    fun shader(size: Size, color: Color): Shader = shader.apply {
        setFloatUniform("size", size.width, size.height)
        setFloatUniform("angle", (PI / 4).toFloat())
        setColorUniform("color", color.toArgb())
    }
}
