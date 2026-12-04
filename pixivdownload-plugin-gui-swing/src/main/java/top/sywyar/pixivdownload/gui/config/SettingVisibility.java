package top.sywyar.pixivdownload.gui.config;

import javax.swing.*;
import javax.swing.text.JTextComponent;
import javax.swing.event.ListDataEvent;
import javax.swing.event.ListDataListener;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.ContainerAdapter;
import java.awt.event.ContainerEvent;
import java.beans.PropertyChangeListener;

/** Visibility of settings content, independent of whether its navigation tab is selected. */
public final class SettingVisibility {
    public static final String KEEP_VISIBLE = "pixivdownload.guiConfig.keepVisible";

    private SettingVisibility() {}

    // Groups can gain an action or a diagnostic even while detached from their navigation tabs.
    public static void observe(Component root, Runnable changed) {
        new Observer(changed).listen(root, true);
    }

    private static final class Observer extends ContainerAdapter implements ListDataListener {
        private final Runnable changed;
        private final ComponentAdapter visibility = new ComponentAdapter() {
            @Override public void componentShown(ComponentEvent e) { changed.run(); }
            @Override public void componentHidden(ComponentEvent e) { changed.run(); }
        };
        private final PropertyChangeListener state;

        Observer(Runnable changed) {
            this.changed = changed;
            state = e -> {
                if ("model".equals(e.getPropertyName()) && e.getSource() instanceof JComboBox<?>) {
                    if (e.getOldValue() instanceof ComboBoxModel<?> old) old.removeListDataListener(this);
                    if (e.getNewValue() instanceof ComboBoxModel<?> current) current.addListDataListener(this);
                }
                if ("enabled".equals(e.getPropertyName()) || "editable".equals(e.getPropertyName())
                        || "model".equals(e.getPropertyName()) || KEEP_VISIBLE.equals(e.getPropertyName())) changed.run();
            };
        }

        void listen(Component c, boolean add) {
            if (add) {
                c.addComponentListener(visibility);
                c.addPropertyChangeListener(state);
            } else {
                c.removeComponentListener(visibility);
                c.removePropertyChangeListener(state);
            }
            if (c instanceof JComboBox<?> combo) {
                if (add) combo.getModel().addListDataListener(this); else combo.getModel().removeListDataListener(this);
            }
            if (c instanceof JPanel || c instanceof JTabbedPane || c instanceof JViewport || c instanceof JScrollPane) {
                Container container = (Container) c;
                if (add) container.addContainerListener(this); else container.removeContainerListener(this);
                for (Component child : container.getComponents()) listen(child, add);
            }
        }

        @Override public void intervalAdded(ListDataEvent e) { changed.run(); }
        @Override public void intervalRemoved(ListDataEvent e) { changed.run(); }
        @Override public void contentsChanged(ListDataEvent e) { changed.run(); }
        @Override public void componentAdded(ContainerEvent e) { listen(e.getChild(), true); changed.run(); }
        @Override public void componentRemoved(ContainerEvent e) { listen(e.getChild(), false); changed.run(); }
    }

    public static boolean keepsGroupVisible(Component component) {
        if (component instanceof JComponent c && Boolean.TRUE.equals(c.getClientProperty(KEEP_VISIBLE))) return true;
        if (component instanceof JComboBox<?> combo) {
            return combo.isEnabled() && (combo.isEditable() || combo.getItemCount() > 1
                    || combo.getItemCount() == 1 && combo.getSelectedIndex() < 0);
        }
        if (component instanceof JEditorPane editor && editor.isEnabled() && editor.getHyperlinkListeners().length > 0) return true;
        if (component instanceof JLabel label && label.isEnabled() && label.isCursorSet()
                && label.getCursor().getType() == Cursor.HAND_CURSOR && label.getMouseListeners().length > 0) return true;
        if (component instanceof JTextComponent text) return text.isEnabled() && text.isEditable();
        if (component instanceof AbstractButton || component instanceof JSpinner || component instanceof JSlider)
            return component.isEnabled();
        if (component instanceof JList<?> list) return list.isEnabled() && list.getModel().getSize() > 0;
        if (component instanceof JTable table) return table.isEnabled() && table.getRowCount() > 0;
        if (component instanceof JTree tree) return tree.isEnabled() && tree.getRowCount() > 0;
        if (component instanceof JProgressBar) return true;
        if (component instanceof JScrollPane scroll) return keepsGroupVisible(scroll.getViewport().getView());
        if (component instanceof JTabbedPane tabs) {
            for (int i = 0; i < tabs.getTabCount(); i++)
                if (tabs.isEnabledAt(i) && keepsGroupVisible(tabs.getComponentAt(i))) return true;
            return false;
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents())
                if (child.isVisible() && keepsGroupVisible(child)) return true;
        }
        return false;
    }
}
