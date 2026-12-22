package org.alex_melan.strata.format.codec.dense;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import org.alex_melan.strata.format.MissingDictionaryException;
import org.alex_melan.strata.format.StrataFormatException;

/**
 * The dense models that come with Strata. Every model that a released version has written chunks with stays in the
 * program for ever, so unlike dictionaries they need no copy in the world.
 *
 * <p>The folder {@code /org/alex_melan/strata/dense/} of the class path holds a file {@code <id>.stdm} for each and
 * {@code index.properties}, whose key {@code default} names the one for new chunks.
 */
public final class DenseModels {

    private static final String FOLDER = "/org/alex_melan/strata/dense/";

    private static final Map<Integer, DenseModel> LOADED = new ConcurrentHashMap<>();

    private DenseModels() {}

    /**
     * The model for new chunks.
     *
     * @throws StrataFormatException if the program's files are damaged or incomplete
     */
    public static DenseModel newest() throws StrataFormatException {
        Properties index = new Properties();
        try (InputStream in = DenseModels.class.getResourceAsStream(FOLDER + "index.properties")) {
            if (in == null) {
                throw new StrataFormatException("This copy of Strata has no dense models");
            }
            index.load(in);
            return byId(Integer.parseUnsignedInt(index.getProperty("default", ""), 16));
        } catch (NumberFormatException e) {
            throw new StrataFormatException("The list of dense models in this copy of Strata is damaged", e);
        } catch (StrataFormatException e) {
            throw e;
        } catch (IOException e) {
            throw new StrataFormatException("Cannot read the list of dense models", e);
        }
    }

    /**
     * The model that a chunk names.
     *
     * @throws MissingDictionaryException if this version of Strata does not have it, or its file is damaged
     */
    public static DenseModel byId(int id) throws StrataFormatException {
        DenseModel model = LOADED.get(id);
        if (model != null) {
            return model;
        }
        synchronized (LOADED) {
            model = LOADED.get(id);
            if (model == null) {
                model = load(id);
                LOADED.put(id, model);
            }
            return model;
        }
    }

    private static DenseModel load(int id) throws StrataFormatException {
        String name = String.format("%08x", id);
        try (InputStream in = DenseModels.class.getResourceAsStream(FOLDER + name + ".stdm")) {
            if (in == null) {
                throw new MissingDictionaryException(id, "This version of Strata does not have the dense model 0x"
                        + name + " required to decode chunk; the world was written by a newer version");
            }
            DenseModel model = DenseModel.load(in.readAllBytes());
            if (model.id() != id) {
                throw new MissingDictionaryException(id, "The dense model 0x" + name + " in this copy of Strata is"
                        + " damaged (its content has the id 0x" + String.format("%08x", model.id()) + ")");
            }
            return model;
        } catch (MissingDictionaryException e) {
            throw e;
        } catch (IOException e) {
            throw new MissingDictionaryException(
                    id, "Cannot load the dense model 0x" + name + " of this copy of Strata: " + e.getMessage(), e);
        }
    }
}
