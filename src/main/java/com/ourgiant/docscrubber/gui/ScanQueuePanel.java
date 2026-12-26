package com.ourgiant.docscrubber.gui;

import com.ourgiant.docscrubber.FolderContents;
import com.ourgiant.docscrubber.parser.ParserRegistry;

import javax.swing.*;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetDropEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/** Drag-and-drop + file-chooser queue of documents to scan. Scanning itself and status display are driven by {@link MainWindow}; this panel only manages membership and selection. */
final class ScanQueuePanel extends JPanel {

    private final ParserRegistry parserRegistry;
    /** Larger folders are confirmed first, even without subfolders. */
    private static final int CONFIRM_ABOVE = 500;

    /** The same files as {@link #listModel}, for constant-time membership checks. */
    private final Set<Path> queued = new LinkedHashSet<>();
    private final DefaultListModel<Path> listModel = new DefaultListModel<>();
    private final JList<Path> list = new JList<>(listModel);

    private Consumer<Path> onFileAdded = p -> {
    };
    private Consumer<Path> onFileRemoved = p -> {
    };
    private Consumer<Path> onSelectionChanged = p -> {
    };
    private Function<Path, String> statusResolver = p -> "scanning...";

    ScanQueuePanel(ParserRegistry parserRegistry) {
        super(new BorderLayout());
        this.parserRegistry = parserRegistry;

        list.setCellRenderer(new StatusCellRenderer());
        list.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                onSelectionChanged.accept(list.getSelectedValue());
            }
        });

        JLabel dropHint = new JLabel("Drag files or folders here, or use Add Files/Folder...", SwingConstants.CENTER);
        dropHint.setForeground(Color.GRAY);
        dropHint.setBorder(Ui.pad(4, 4, 4, 4));

        JButton addButton = new JButton("Add Files/Folder...");
        addButton.addActionListener(e -> chooseFiles());
        JButton removeButton = new JButton("Remove");
        removeButton.addActionListener(e -> removeSelected());
        JButton removeAllButton = new JButton("Remove All");
        removeAllButton.addActionListener(e -> removeAllFiles());

        JPanel buttons = new JPanel(Ui.row(FlowLayout.LEFT, 5, 5));
        buttons.add(addButton);
        buttons.add(removeButton);
        buttons.add(removeAllButton);

        add(dropHint, BorderLayout.NORTH);
        add(new JScrollPane(list), BorderLayout.CENTER);
        add(buttons, BorderLayout.SOUTH);

        new DropTarget(list, DnDConstants.ACTION_COPY, new DropHandler());
        new DropTarget(this, DnDConstants.ACTION_COPY, new DropHandler());
    }

    /** Called for every file added, including one already in the queue, which should be scanned again. */
    void setOnFileAdded(Consumer<Path> listener) {
        this.onFileAdded = listener;
    }

    void setOnFileRemoved(Consumer<Path> listener) {
        this.onFileRemoved = listener;
    }

    void setOnSelectionChanged(Consumer<Path> listener) {
        this.onSelectionChanged = listener;
    }

    void setStatusResolver(Function<Path, String> resolver) {
        this.statusResolver = resolver;
    }

    void refreshStatus() {
        list.repaint();
    }

    /** Silently adds a file detected by the directory watcher; unlike {@link #chooseFiles()} there's no dialog to warn against, so unsupported types are just ignored. */
    void addWatchedFile(Path path) {
        if (parserRegistry.isSupported(path)) {
            addSupportedFile(path);
        }
    }

    void chooseFiles() {
        JFileChooser chooser = new JFileChooser();
        chooser.setMultiSelectionEnabled(true);
        chooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        chooser.setFileFilter(new FileNameExtensionFilter(
            "Supported documents (txt, md, docx, pptx, xlsx and their macro and template forms, eml, pdf, json, yaml, xml, ts, tsx, js, jsx, py, html, csv)",
            "txt", "md", "markdown", "docx", "docm", "dotx", "dotm", "pptx", "pptm", "potx", "potm", "xlsx", "xlsm", "xltx", "xltm", "eml", "pdf", "json", "yaml", "yml", "xml",
            "ts", "tsx", "js", "jsx", "py", "html", "htm", "xhtml", "csv"));
        int result = chooser.showOpenDialog(this);
        if (result == JFileChooser.APPROVE_OPTION) {
            for (File f : chooser.getSelectedFiles()) {
                addPath(f.toPath());
            }
        }
    }

    private void removeSelected() {
        remove(new HashSet<>(list.getSelectedValuesList()));
    }

    private void removeAllFiles() {
        remove(new HashSet<>(queued));
    }

    private void remove(Set<Path> paths) {
        if (paths.isEmpty()) {
            return;
        }
        queued.removeAll(paths);
        listModel.clear();
        listModel.addAll(queued);
        paths.forEach(onFileRemoved);
    }

    /** Every file in the queue, in the order shown. */
    List<Path> files() {
        return List.copyOf(queued);
    }

    /** Dispatches a chosen or dropped path: a single file goes through the usual supported-type check (with a warning dialog if not), a folder is read in the background and only its supported files are considered — a folder can easily contain hundreds of irrelevant files, and a per-file warning popup for each would be unusable. See {@link #chooseFrom} for subfolders and limits. */
    private void addPath(Path path) {
        if (Files.isDirectory(path)) {
            addFolderAsync(path);
        } else {
            addFile(path);
        }
    }

    private void addFile(Path path) {
        if (!parserRegistry.isSupported(path)) {
            JOptionPane.showMessageDialog(this, "Unsupported file type: " + path.getFileName(), "Unsupported file", JOptionPane.WARNING_MESSAGE);
            return;
        }
        addSupportedFile(path);
    }

    private void addFolderAsync(Path dir) {
        new SwingWorker<FolderContents, Void>() {
            @Override
            protected FolderContents doInBackground() throws IOException {
                return FolderContents.read(dir, parserRegistry::isSupported);
            }

            @Override
            protected void done() {
                try {
                    addSupportedFiles(chooseFrom(dir, get()));
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    JOptionPane.showMessageDialog(ScanQueuePanel.this,
                        "Could not read folder \"" + dir.getFileName() + "\": " + cause.getMessage(),
                        "Folder read error", JOptionPane.WARNING_MESSAGE);
                }
            }
        }.execute();
    }

    /**
     * Which of a folder's files to add. Subfolders are only ever included on request, and a folder
     * over the limit is refused rather than cut short: a partial scan could pass for a full one.
     */
    private List<Path> chooseFrom(Path dir, FolderContents contents) {
        String name = "\"" + (dir.getFileName() == null ? dir : dir.getFileName()) + "\"";
        String limit = String.format("%,d", FolderContents.MAX_FILES);
        int direct = contents.direct().size();
        if (contents.tooManyDirect()) {
            JOptionPane.showMessageDialog(this, name + " holds more than " + limit + " files, too many to scan at once.\n"
                + "Add a smaller folder, or pick the files you need.", "Too many files", JOptionPane.WARNING_MESSAGE);
            return List.of();
        }

        boolean hasNested = contents.tooManyNested() || !contents.nested().isEmpty();
        String unreadable = contents.unreadableFolders() == 0 ? ""
            : "\n\nSome subfolders or files could not be read and are not included: " + contents.unreadableFolders() + ".";
        if (!hasNested) {
            if (direct == 0) {
                JOptionPane.showMessageDialog(this, "No supported files found in " + name + "." + unreadable,
                    "Nothing to scan", JOptionPane.INFORMATION_MESSAGE);
                return List.of();
            }
            if (direct <= CONFIRM_ABOVE && unreadable.isEmpty()) {
                return contents.direct();
            }
        }

        String thisFolder = (hasNested ? "This folder only (" : "Add all (") + String.format("%,d", direct) + ")";
        String withSubfolders = "Include subfolders (" + String.format("%,d", direct + contents.nested().size()) + ")";
        List<String> options = new ArrayList<>();
        if (direct > 0) {
            options.add(thisFolder);
        }
        if (hasNested && !contents.tooManyNested()) {
            options.add(withSubfolders);
        }
        options.add("Cancel");

        String message;
        if (contents.tooManyNested()) {
            message = "The subfolders of " + name + " hold too many files to scan at once (the limit is " + limit + ").\n"
                + "To scan those, add a smaller folder.";
        } else if (hasNested) {
            message = name + " has subfolders with files that can be scanned.\nWhich files do you want to add?";
        } else {
            message = name + " has " + String.format("%,d", direct) + " files to scan. Add them all?";
        }
        int choice = JOptionPane.showOptionDialog(this, message + unreadable, "Add folder", JOptionPane.DEFAULT_OPTION,
            JOptionPane.QUESTION_MESSAGE, null, options.toArray(), options.getFirst());
        if (choice < 0) {
            return List.of();
        }
        String chosen = options.get(choice);
        return chosen.equals(thisFolder) ? contents.direct() : chosen.equals(withSubfolders) ? contents.all() : List.of();
    }

    private void addSupportedFile(Path path) {
        addSupportedFiles(List.of(path));
    }

    private void addSupportedFiles(List<Path> paths) {
        if (paths.isEmpty()) {
            return;
        }
        List<Path> added = paths.stream().filter(queued::add).toList();
        listModel.addAll(added);
        // By index: finding a value in the list is a linear search.
        int last = added.isEmpty() ? listModel.indexOf(paths.getLast()) : listModel.size() - 1;
        list.setSelectedIndex(last);
        list.ensureIndexIsVisible(last);
        // A file already in the queue is scanned again too: adding it again usually means it changed.
        paths.forEach(onFileAdded);
    }

    private final class DropHandler extends java.awt.dnd.DropTargetAdapter {
        @Override
        public void drop(DropTargetDropEvent event) {
            event.acceptDrop(DnDConstants.ACTION_COPY);
            Transferable transferable = event.getTransferable();
            try {
                if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    @SuppressWarnings("unchecked")
                    List<File> files = (List<File>) transferable.getTransferData(DataFlavor.javaFileListFlavor);
                    for (File f : files) {
                        addPath(f.toPath());
                    }
                    event.dropComplete(true);
                } else {
                    event.dropComplete(false);
                }
            } catch (UnsupportedFlavorException | IOException e) {
                event.dropComplete(false);
            }
        }
    }

    private final class StatusCellRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            Component c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            if (value instanceof Path path && c instanceof JLabel label) {
                String status = statusResolver.apply(path);
                label.setText(path.getFileName() + (status == null || status.isBlank() ? "" : " — " + status));
            }
            return c;
        }
    }
}
