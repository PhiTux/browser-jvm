/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

import java.awt.AWTException;
import java.awt.BufferCapabilities;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.Image;
import java.awt.ImageCapabilities;
import java.awt.Rectangle;
import java.awt.Transparency;
import java.awt.Window;
import java.awt.geom.AffineTransform;
import java.awt.image.ColorModel;
import java.awt.image.DirectColorModel;
import java.awt.image.WritableRaster;

import sun.awt.image.OffScreenImage;
import sun.awt.image.SunVolatileImage;
import sun.lwawt.LWComponentPeer;
import sun.lwawt.LWGraphicsConfig;

final class WasmGraphicsConfig extends GraphicsConfiguration implements LWGraphicsConfig {
    private static final int MAX_SIZE = 8192;

    private final WasmGraphicsDevice device;

    WasmGraphicsConfig(WasmGraphicsDevice device) {
        this.device = device;
    }

    @Override
    public GraphicsDevice getDevice() {
        return device;
    }

    @Override
    public ColorModel getColorModel() {
        return getColorModel(Transparency.OPAQUE);
    }

    @Override
    public ColorModel getColorModel(int transparency) {
        return switch (transparency) {
            case Transparency.OPAQUE -> new DirectColorModel(24, 0xff0000, 0xff00, 0xff);
            case Transparency.BITMASK -> new DirectColorModel(25, 0xff0000, 0xff00, 0xff, 0x1000000);
            case Transparency.TRANSLUCENT -> ColorModel.getRGBdefault();
            default -> null;
        };
    }

    @Override
    public AffineTransform getDefaultTransform() {
        return new AffineTransform();
    }

    @Override
    public AffineTransform getNormalizingTransform() {
        double scale = 96 / 72.0;
        return new AffineTransform(scale, 0, 0, scale, 0, 0);
    }

    @Override
    public Rectangle getBounds() {
        return device.getBounds();
    }

    @Override
    public BufferCapabilities getBufferCapabilities() {
        return new BufferCapabilities(new ImageCapabilities(false), new ImageCapabilities(false),
            BufferCapabilities.FlipContents.COPIED);
    }

    // ---- LWGraphicsConfig ----

    @Override
    public int getMaxTextureWidth() {
        return MAX_SIZE;
    }

    @Override
    public int getMaxTextureHeight() {
        return MAX_SIZE;
    }

    @Override
    public void assertOperationSupported(int numBuffers, BufferCapabilities caps) throws AWTException {
        if (numBuffers > 3) throw new AWTException("Only double and triple buffering are supported");
        if (caps.getFlipContents() == BufferCapabilities.FlipContents.PRIOR) {
            throw new AWTException("FlipContents.PRIOR is not supported");
        }
    }

    @Override
    public Image createBackBuffer(LWComponentPeer<?, ?> peer) {
        Rectangle r = peer.getBounds();
        return new SunVolatileImage(this, Math.max(1, r.width), Math.max(1, r.height),
            peer.isTranslucent() ? Transparency.TRANSLUCENT : Transparency.OPAQUE, null);
    }

    @Override
    public void destroyBackBuffer(Image backBuffer) {
        if (backBuffer != null) backBuffer.flush();
    }

    @Override
    public void flip(LWComponentPeer<?, ?> peer, Image backBuffer, int x1, int y1, int x2, int y2,
                     BufferCapabilities.FlipContents flipAction) {
        Graphics g = peer.getGraphics();
        if (g == null) return;
        try {
            g.drawImage(backBuffer, x1, y1, x2, y2, x1, y1, x2, y2, null);
        } finally {
            g.dispose();
        }
        if (flipAction == BufferCapabilities.FlipContents.BACKGROUND) {
            Graphics2D bg = (Graphics2D) backBuffer.getGraphics();
            try {
                bg.setBackground(peer.getBackground());
                bg.clearRect(0, 0, backBuffer.getWidth(null), backBuffer.getHeight(null));
            } finally {
                bg.dispose();
            }
        }
    }

    @Override
    public Image createAcceleratedImage(Component target, int width, int height) {
        ColorModel model = getColorModel(target instanceof Window w && !w.isOpaque()
            ? Transparency.TRANSLUCENT : Transparency.OPAQUE);
        WritableRaster raster = model.createCompatibleWritableRaster(width, height);
        return new OffScreenImage(target, model, raster, model.isAlphaPremultiplied());
    }
}
