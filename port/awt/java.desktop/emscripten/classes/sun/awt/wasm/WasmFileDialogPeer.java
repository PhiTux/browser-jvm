/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

import java.awt.*;
import java.awt.event.FocusEvent;
import java.awt.event.PaintEvent;
import java.awt.image.ColorModel;
import java.awt.image.VolatileImage;
import java.awt.peer.ComponentPeer;
import java.awt.peer.ContainerPeer;
import java.awt.peer.FileDialogPeer;
import java.io.File;
import java.io.FilenameFilter;
import java.util.List;

import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;

import sun.awt.AWTAccessor;
import sun.java2d.pipe.Region;

/** java.awt.FileDialog, by way of Swing's file chooser. The files are the JVM's own. */
final class WasmFileDialogPeer implements FileDialogPeer {
    private final FileDialog target;
    private JFileChooser chooser;

    WasmFileDialogPeer(FileDialog target) {
        this.target = target;
    }

    @Override
    public void setVisible(boolean visible) {
        if (visible) SwingUtilities.invokeLater(this::choose);
        else SwingUtilities.invokeLater(() -> {
            if (chooser != null) chooser.cancelSelection();
        });
    }

    private void choose() {
        chooser = new JFileChooser(target.getDirectory() != null ? target.getDirectory() : System.getProperty("user.dir"));
        if (target.getFile() != null) chooser.setSelectedFile(new File(chooser.getCurrentDirectory(), target.getFile()));
        if (target.getTitle() != null && !target.getTitle().isEmpty()) chooser.setDialogTitle(target.getTitle());
        chooser.setMultiSelectionEnabled(target.isMultipleMode());
        int answer = target.getMode() == FileDialog.SAVE ? chooser.showSaveDialog(target.getOwner())
            : chooser.showOpenDialog(target.getOwner());
        AWTAccessor.FileDialogAccessor dialog = AWTAccessor.getFileDialogAccessor();
        if (answer == JFileChooser.APPROVE_OPTION) {
            File file = chooser.getSelectedFile();
            File[] files = target.isMultipleMode() ? chooser.getSelectedFiles() : new File[] {file};
            dialog.setDirectory(target, file.getParent() + File.separator);
            dialog.setFile(target, file.getName());
            dialog.setFiles(target, files);
        } else dialog.setFile(target, null);
        chooser = null;
        target.setVisible(false);
    }

    @Override public void setFile(String file) { }
    @Override public void setDirectory(String dir) { }
    @Override public void setFilenameFilter(FilenameFilter filter) { }
    @Override public void setTitle(String title) { }
    @Override public void setResizable(boolean resizable) { }
    @Override public void blockWindows(List<Window> windows) { }
    @Override public void toFront() { }
    @Override public void toBack() { }
    @Override public void updateAlwaysOnTopState() { }
    @Override public void updateFocusableWindowState() { }
    @Override public void setModalBlocked(Dialog blocker, boolean blocked) { }
    @Override public void updateMinimumSize() { }
    @Override public void updateIconImages() { }
    @Override public void setOpacity(float opacity) { }
    @Override public void setOpaque(boolean isOpaque) { }
    @Override public void updateWindow() { }
    @Override public Insets getInsets() { return new Insets(0, 0, 0, 0); }
    @Override public void beginValidate() { }
    @Override public void endValidate() { }
    @Override public void beginLayout() { }
    @Override public void endLayout() { }
    @Override public boolean isObscured() { return false; }
    @Override public boolean canDetermineObscurity() { return false; }
    @Override public void setEnabled(boolean e) { }
    @Override public void paint(Graphics g) { }
    @Override public void print(Graphics g) { }
    @Override public void setBounds(int x, int y, int width, int height, int op) { }
    @Override public void handleEvent(AWTEvent e) { }
    @Override public void coalescePaintEvent(PaintEvent e) { }
    @Override public Point getLocationOnScreen() { return new Point(); }
    @Override public Dimension getPreferredSize() { return target.getSize(); }
    @Override public Dimension getMinimumSize() { return target.getSize(); }
    @Override public ColorModel getColorModel() { return getGraphicsConfiguration().getColorModel(); }
    @Override public Graphics getGraphics() { return null; }
    @Override public FontMetrics getFontMetrics(Font font) { return null; }
    @Override public void dispose() { }
    @Override public void setForeground(Color c) { }
    @Override public void setBackground(Color c) { }
    @Override public void setFont(Font f) { }
    @Override public void updateCursorImmediately() { }
    @Override public boolean requestFocus(Component child, boolean temporary, boolean focusedWindowChangeAllowed,
                                          long time, FocusEvent.Cause cause) { return false; }
    @Override public boolean isFocusable() { return false; }
    @Override public Image createImage(int width, int height) { return null; }
    @Override public VolatileImage createVolatileImage(int width, int height) { return null; }
    @Override public GraphicsConfiguration getGraphicsConfiguration() {
        return GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration();
    }
    @Override public GraphicsConfiguration getAppropriateGraphicsConfiguration(GraphicsConfiguration gc) { return gc; }
    @Override public boolean handlesWheelScrolling() { return false; }
    @Override public void createBuffers(int numBuffers, BufferCapabilities caps) { }
    @Override public Image getBackBuffer() { return null; }
    @Override public void flip(int x1, int y1, int x2, int y2, BufferCapabilities.FlipContents flipAction) { }
    @Override public void destroyBuffers() { }
    @Override public void reparent(ContainerPeer newContainer) { }
    @Override public boolean isReparentSupported() { return false; }
    @Override public void layout() { }
    @Override public void applyShape(Region shape) { }
    @Override public void setZOrder(ComponentPeer above) { }
    @Override public boolean updateGraphicsData(GraphicsConfiguration gc) { return false; }
}
