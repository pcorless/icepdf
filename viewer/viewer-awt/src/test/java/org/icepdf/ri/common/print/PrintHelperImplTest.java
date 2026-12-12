package org.icepdf.ri.common.print;

import org.junit.jupiter.api.Test;

import javax.print.attribute.HashPrintRequestAttributeSet;
import javax.print.attribute.PrintRequestAttributeSet;
import javax.print.attribute.standard.DialogOwner;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.ColorModel;

import static org.junit.jupiter.api.Assertions.*;

public class PrintHelperImplTest {
    @Test
    void linuxStyleCoordinates() {
        GraphicsConfiguration gc = new DummyGraphicsConfiguration(new Rectangle(0, 0, 1920, 1080));
        Window window = new DummyWindow(100, 100);
        Point p = PrintHelperImpl.calculateDialogPosition(window, null, gc);
        assertEquals(150, p.x);
        assertEquals(150, p.y);
    }

    @Test
    void windowsStyleNegativeCoordinates() {
        GraphicsConfiguration gc = new DummyGraphicsConfiguration(new Rectangle(-1920, 0, 1920, 1080));
        Window window = new DummyWindow(-1920, 100);
        Point p = PrintHelperImpl.calculateDialogPosition(window, null, gc);
        // relative to the monitor: ServiceUI.printDialog adds the monitor's origin itself
        assertEquals(50, p.x);
        assertEquals(150, p.y);
    }

    @Test
    void monitorRightOfPrimary() {
        GraphicsConfiguration gc = new DummyGraphicsConfiguration(new Rectangle(1920, 0, 2560, 1440));
        Window window = new DummyWindow(2020, 200);
        Point p = PrintHelperImpl.calculateDialogPosition(window, null, gc);
        assertEquals(150, p.x);
        assertEquals(250, p.y);
    }

    @Test
    void monitorBelowPrimary() {
        GraphicsConfiguration gc = new DummyGraphicsConfiguration(new Rectangle(0, 1080, 1920, 1080));
        Window window = new DummyWindow(300, 1180);
        Point p = PrintHelperImpl.calculateDialogPosition(window, null, gc);
        assertEquals(350, p.x);
        assertEquals(150, p.y);
    }

    @Test
    void windowHangingOffMonitorIsClamped() {
        GraphicsConfiguration gc = new DummyGraphicsConfiguration(new Rectangle(-1920, 0, 1920, 1080));
        Window window = new DummyWindow(-2200, -300);
        Point p = PrintHelperImpl.calculateDialogPosition(window, null, gc);
        assertEquals(0, p.x);
        assertEquals(0, p.y);
    }

    @Test
    void dialogOwnerIsAddedOnceAndOnlyForAWindow() {
        PrintRequestAttributeSet attributes = new HashPrintRequestAttributeSet();
        assertFalse(PrintHelperImpl.addDialogOwner(attributes, null));
        assertFalse(attributes.containsKey(DialogOwner.class));

        Window window = new DummyWindow(0, 0);
        assertTrue(PrintHelperImpl.addDialogOwner(attributes, window));
        assertSame(window, ((DialogOwner) attributes.get(DialogOwner.class)).getOwner());

        // an owner already set, by an embedding application say, is left alone
        assertFalse(PrintHelperImpl.addDialogOwner(attributes, new DummyWindow(0, 0)));
        assertSame(window, ((DialogOwner) attributes.get(DialogOwner.class)).getOwner());
    }

    // Minimal dummy classes for test
    static class DummyWindow extends Window {
        private final int x, y;

        DummyWindow(int x, int y) {
            super((Frame) null);
            this.x = x;
            this.y = y;
        }

        @Override
        public int getX() {
            return x;
        }

        @Override
        public int getY() {
            return y;
        }
    }

    static class DummyGraphicsConfiguration extends GraphicsConfiguration {
        private final Rectangle bounds;

        DummyGraphicsConfiguration(Rectangle bounds) {
            this.bounds = bounds;
        }

        @Override
        public Rectangle getBounds() {
            return bounds;
        }

        // ...other methods throw UnsupportedOperationException...
        @Override
        public GraphicsDevice getDevice() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ColorModel getColorModel() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ColorModel getColorModel(int transparency) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AffineTransform getDefaultTransform() {
            throw new UnsupportedOperationException();
        }

        @Override
        public AffineTransform getNormalizingTransform() {
            throw new UnsupportedOperationException();
        }
    }
}
