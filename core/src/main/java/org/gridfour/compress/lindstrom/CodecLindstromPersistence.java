/*
 * The MIT License
 *
 * Copyright 2026 G. W. Lucas.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

 /*
 * -----------------------------------------------------------------------
 *
 * Revision History:
 * Date     Name         Description
 * ------   ---------    -------------------------------------------------
 * 10/2026  G. Lucas     Modified from CodecFloat.java
 *
 * Notes:
 *   Lindstrom & Isenburg using persistence predictor with a seed and 
 *   carry-down test.  Method described in
 *
 *       Lindstrom, P., and Isenburg, M. (2006). 
 *       Fast and efficient compression of floating-point data.
 *       IEEE Transactions on Visualization and Computer Graphics, 12(5), 1245–1250.
 *       https://doi.org/10.1109/TVCG.2006.143
 *
 *
 * Access pattern for encoding and decoding -----------------------------
 *   For the persistence predictor, the predicted value is simply
 *   the value of the previous cell that had valid data. 
 *   Normally, that is just an earlier cell on the same row/
 *   At the start of each row, use the first valid cell in the previous row.
 *   Special handling is required for handling fill-value cells. 
 *   The following logic applies a "carry down" rule for providing
 *   predicted values at the beginning of each row.  
 *
 *     0.  The seed value is provided directly from the non-compressed
 *         preamble of the packing.
 *
 *     1.  The first valid cell in the grid is assigned the seed value
 *         So the for first row containing valid data, the "prior" value
 *         is initialized with the seed value.  Thuis the first valid cell
 *         in the grid does not have to be included in the compressed packing
 *
 *     2.  After the first row, we populate the first columm in a row
 *         with the first valid cell from the preceding row. 
 *
 * -----------------------------------------------------------------------
 */
package org.gridfour.compress.lindstrom;

import java.io.IOException;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.gridfour.compress.ICompressionDecoder;
import org.gridfour.compress.ICompressionEncoder;
import org.gridfour.compress.canonicalHuffman.BitSymbolCoder;
import org.gridfour.io.BitInputStore;
import org.gridfour.io.BitOutputStore;

/**
 * Provides data compression and decompression for floating-point values using
 * the method described by Lindstrom &amp; Isenberg.
 *
 * Integer values are not supported.
 */
strictfp public class CodecLindstromPersistence implements ICompressionEncoder, ICompressionDecoder {

    static final int BIAS_HIGH = 33;
    static final int BIAS_LOW = 1;

    static class CodeStore {

        final byte[] code;
        int nCode;
        int index;

        CodeStore(int nCellsInGrid) {
            code = new byte[nCellsInGrid * 5];
        }

        CodeStore(byte[] code) {
            this.code = code;
        }

        void record(int bias, long d) {
            // find the index for the most significant bit.  because Java does
            // not support unsigned integers, we use a type of long for d,
            // but really it content is a 32 bit integer.  Also, the Java
            // API has a method for leading zeros, but nothing for 
            // the most significant bit index, so we do a little arithmetic
            // to get the value needed for the algorithm.
            int k = 63 - Long.numberOfLeadingZeros(d);
            long bits = d - (1L << k);
            code[nCode++] = (byte) (bias + k);  // store the symbol code
            // now store the remaining k bits. the most-significant bit
            // will always be one and can be deduced during extraction from the
            // value of the symbol code.
            int nByte = (k + 7) / 8;
            for (int i = nByte - 1; i >= 0; i--) {
                int b = (int) (bits >> (i * 8)) & 0xff;
                code[nCode++] = (byte) b;
            }
        }

        void recordZero() {
            code[nCode++] = 0;
        }

        long getRemainder(int k) {
            if (k == 0) {
                return 0;
            }

            int nBytes = (k + 7) / 8;
            long result = code[index++] & 0xff;
            for (int i = 1; i < nBytes; i++) {
                result = (result << 8) | (code[index++] & 0xff);
            }
            return result;
        }
    }

    // Forward transform for the float-to-ordered-integer mapping
    int forward(float value) {
        int f = Float.floatToRawIntBits(value);
        // Arithmetic shift right (>> 31) fills all 32 bits with the sign bit:
        // If negative (sign bit 1): mask becomes 0xFFFFFFFF (-1)
        // If positive (sign bit 0): mask becomes 0x80000000
        int mask = (f >> 31) | 0x80000000;
        return f ^ mask;
    }

    // Inverse transform for the float-to-ordered-integer mapping
    float inverse(int mapped) {
        // After forward mapping, the sign bit is flipped:
        // If original was negative, MSB is 0 -> (~mapped >> 31) is 0xFFFFFFFF
        // If original was positive, MSB is 1 -> (~mapped >> 31) is 0x00000000
        int mask = (~mapped >> 31) | 0x80000000;
        int f = mapped ^ mask;
        return Float.intBitsToFloat(f);
    }

    // Using the value and prediction, calculate the delta and store
    void encodePrediction(float value, float pred, CodeStore store) {
        long v = forward(value) & 0xffffffffL;
        long p = forward(pred) & 0xffffffffL;
        if (p < v) {
            long d = v - p;
            store.record(BIAS_HIGH, d);
        } else if (p > v) {
            long d = p - v;
            store.record(BIAS_LOW, d);
        } else {
            store.recordZero();
        }
    }

    float decodePrediction(float prediction, CodeStore codeStore) {
        int symbol = codeStore.code[codeStore.index++];
        if (symbol == 0) {
            return prediction;
        }

        long p = forward(prediction) & 0xffffffffL;
        long v;
        if (symbol >= BIAS_HIGH) {
            int k = symbol - BIAS_HIGH;
            long d = (1L << k) | codeStore.getRemainder(k);
            v = p + d;
        } else {
            int k = symbol - BIAS_LOW;
            long d = (1L << k) | codeStore.getRemainder(k);
            v = p - d;
        }
        return inverse((int) v);
    }

    static class SimpleStats {

        long nSum;
        long sum;

        double eSum;

        void addCount(int counts) {
            sum += counts;
            nSum++;
        }

        void surveyPacking(int n, int offset, byte[] packing) {
            if (n == 0) {
                return;
            }
            int[] count = new int[256];
            for (int i = 0; i < n; i++) {
                count[packing[i + offset] & 0xff]++;
            }

            double e = 0;
            for (int i = 0; i < 256; i++) {
                if (count[i] > 0) {
                    double p = (double) count[i] / (double) n;
                    e += p * Math.log(p);
                }
            }

            eSum += -e / Math.log(2.0);
        }

        double getAvgCount() {
            if (nSum == 0) {
                return 0;
            }
            return sum / (double) nSum;
        }

        void clear() {
            nSum = 0;
            sum = 0;
            eSum = 0;
        }

        double getAvgEntropy() {
            if (nSum == 0) {
                return Double.NaN;
            }
            return eSum / nSum;
        }
    }

    int nCellsInTile;
    boolean wasDataEncoded;

    static SimpleStats sTotal = new SimpleStats();  // total byte count
    static SimpleStats sPopFlags = new SimpleStats();  // bytes for pop flags
    static SimpleStats sPopulated = new SimpleStats();  // count populated cells
    static SimpleStats sSymbolCode = new SimpleStats();
    static SimpleStats sBody = new SimpleStats();
    static SimpleStats sSymbols = new SimpleStats();
    static SimpleStats sRemainderBytes = new SimpleStats();
    static SimpleStats sRemainders = new SimpleStats();  // the bit count for remainders
    static SimpleStats sZeroSymbols = new SimpleStats();  // the bit count for remainders

    private int packInteger(byte[] output, int offset, int iValue) {
        output[offset] = (byte) (iValue & 0xff);
        output[offset + 1] = (byte) ((iValue >> 8) & 0xff);
        output[offset + 2] = (byte) ((iValue >> 16) & 0xff);
        output[offset + 3] = (byte) ((iValue >> 24) & 0xff);
        return offset + 4;
    }

    private int unpackInteger(byte[] input, int offset) {
        return (input[offset] & 0xff)
                | ((input[offset + 1] & 0xff) << 8)
                | ((input[offset + 2] & 0xff) << 16)
                | ((input[offset + 3] & 0xff) << 24);

    }

    private float unpackFloat(byte[] output, int offset) {
        int bits = unpackInteger(output, offset);
        return Float.intBitsToFloat(bits);
    }

    private int packFloat(byte[] output, int offset, float f) {
        int iValue = Float.floatToRawIntBits(f);
        return packInteger(output, offset, iValue);
    }

    @Override
    public int[] decode(int nRows, int nColumns, int fillValue, byte[] packing) throws IOException {
        throw new IOException(
                "Attempt to decode an integral format not supported by this CODEC");
    }

    @Override
    public byte[] encode(int codecIndex, int nRows, int nCols, int fillValue, int[] values) {
        throw new IllegalArgumentException(
                "Attempt to enccode an integral format not supported by this CODEC");
    }

    @Override
    public void analyze(int nRows, int nColumns, byte[] packing) throws IOException {
        nCellsInTile = nRows * nColumns;
        wasDataEncoded = true;
        byte[] codes = new byte[nCellsInTile * 5];

        sTotal.addCount(packing.length);

        int offset = 5;
        BitInputStore input = new BitInputStore(packing, offset, packing.length - offset);
        BitSymbolCoder bitCoder = new BitSymbolCoder();
        byte[] noDataBits = bitCoder.decodeBitSymbols(input, nRows, nColumns);
        int nPopulated = 0;
        for (int i = 0; i < noDataBits.length; i++) {
            if (noDataBits[i] == 0) {
                nPopulated++;
            }
        }
        sPopulated.addCount(nPopulated);
        int postPopPos = input.getPosition();
        int postPopPosInBytes = (postPopPos + 7) / 8;
        sPopFlags.addCount(postPopPosInBytes);

        sBody.addCount(packing.length - postPopPosInBytes);

        offset += postPopPosInBytes;
        int nDecoded = doInflate(packing, offset, packing.length - offset, codes, codes.length);
        sSymbolCode.addCount(nDecoded);
        sSymbolCode.surveyPacking(nDecoded, 0, codes);

        byte[] symbols = new byte[nCellsInTile];
        int nSymbols = 0;

        int sumZeroSymbols = 0;
        byte[] remainders = new byte[nCellsInTile * 5];
        int nRemainders = 0;
        int iCode = 0;
        while (iCode < nDecoded) {
            int symbol = codes[iCode++];
            symbols[nSymbols++] = (byte) symbol;
            if (symbol == 0) {
                sumZeroSymbols++;
            } else if (symbol > 0) {
                int k;
                if (symbol >= BIAS_HIGH) {
                    k = symbol - BIAS_HIGH;
                } else { // symbol>=BIAS_LOW{
                    k = symbol - BIAS_LOW;
                }
                if (k == 0) {
                    sumZeroSymbols++;
                }
                sRemainders.addCount(k);
                int nBytes = (k + 7) / 8;
                for (int i = 0; i < nBytes; i++) {
                    remainders[nRemainders++] = codes[iCode++];
                }
            }
        }

        sSymbols.addCount(nSymbols);
        sZeroSymbols.addCount(sumZeroSymbols);
        sRemainderBytes.addCount(nRemainders);
        sSymbols.surveyPacking(nSymbols, 0, symbols);
        sRemainderBytes.surveyPacking(nRemainders, 0, remainders);
    }

    String getLabel() {
        return "LindstromPersistence";
    }

    @Override
    public void reportAnalysisData(PrintStream ps, int nTilesInRaster) {
        if (nCellsInTile == 0) {
            // no statistics were gathered, do nothing
            return;
        }
        if (wasDataEncoded) {
            double uncompressedBytesPerTile = nCellsInTile * 4;
            double avgBytesPerTile = sTotal.getAvgCount();
            double avgBytesPerSample = avgBytesPerTile / nCellsInTile;
            double avgBitsPerSample = avgBytesPerSample * 8;

            double avgPopulatedCellsPerTile = sPopulated.getAvgCount();
            double avgCodesPerTile = sSymbolCode.getAvgCount();
            double avgCodesEntropyPerTile = sSymbolCode.getAvgEntropy();
            double avgSymbolEntropyPerTile = sSymbols.getAvgEntropy();
            double avgRemaindersEntropyPerTile = sRemainderBytes.getAvgEntropy();
            double avgRemainderBytesPerTile = sRemainderBytes.getAvgCount();
            double avgZeroSymbolsPerTile = sZeroSymbols.getAvgCount();
            double avgSymbolsWithRemainders = avgPopulatedCellsPerTile - 1 - avgZeroSymbolsPerTile;

            ps.println(getLabel());
            ps.format("   Times Used: %d%n", sTotal.nSum);
            ps.format("   Total bytes for storage: %d%n", sTotal.sum);
            ps.println();
            ps.println("   Tile statistics (compressed) ---------");
            ps.format("   Packing overhead:               %12.2f bytes/tile%n", 1.0);
            ps.format("   Population flags:               %12.2f bytes/tile%n", sPopFlags.getAvgCount());
            ps.format("   Body:                           %12.2f bytes/tile%n", sBody.getAvgCount());
            ps.format("   Average bytes/tile              %12.2f (reduced to %7.4f%%)%n",
                    avgBytesPerTile,
                    100.0 * avgBytesPerTile / uncompressedBytesPerTile);
            ps.format("   Average bytes/sample            %12.2f%n", avgBytesPerSample);
            ps.format("   Average bits/sample             %12.2f%n", avgBitsPerSample);

            ps.println();
            ps.println("   Tile statistics (decompressed) ---------");
            ps.format("   Average populated cells         %12.2f (%5.2f%%)%n",
                    avgPopulatedCellsPerTile, 100.0 * avgPopulatedCellsPerTile / (double) nCellsInTile);
            ps.format("   Average bytes for codes         %12.2f (symbols and remainders)%n", avgCodesPerTile);
            ps.format("   Average code entropy            %12.2f bits/byte%n", avgCodesEntropyPerTile);
            ps.format("   Average symbol entropy          %12.2f bits/symbol%n", avgSymbolEntropyPerTile);
            ps.format("   Average symbols no remainders   %12.2f%n", avgZeroSymbolsPerTile);
            ps.format("   Average symbols with remainders %12.2f%n", avgSymbolsWithRemainders);
            ps.format("   Average bits/remainder          %12.2f%n", sRemainders.getAvgCount());
            ps.format("   Average remainder entropy       %12.2f bits/byte%n", avgRemaindersEntropyPerTile);
            ps.format("   Average bytes for remainders    %12.2f%n", avgRemainderBytesPerTile);
        } else {
            ps.println("Gridfour_S100bybrid (not used)");
        }
    }

    @Override
    public void clearAnalysisData() {
        sTotal.clear();
        sPopFlags.clear();
        sPopulated.clear();
        sSymbolCode.clear();
        sBody.clear();
        sSymbols.clear();
        sRemainderBytes.clear();
        sRemainders.clear();
        sZeroSymbols.clear();
    }

    byte[] doDeflate(byte[] input, int nInput) {
        // we always reset the deflater after operation to ensure
        // that it does not retain any objects generated during the compression.
        Deflater deflater = new Deflater(9);
        deflater.setInput(input, 0, nInput);
        deflater.finish();
        byte[] resultB = new byte[input.length + 128];
        int dB = deflater.deflate(resultB, 0, resultB.length, Deflater.FULL_FLUSH);
        if (dB <= 0) {
            // deflate failed
            throw new RuntimeException("Deflate failed");
        }
        return Arrays.copyOf(resultB, dB);

    }

    int doInflate(byte[] input, int offset, int length, byte[] output, int outputLength) {
        Inflater inflater = new Inflater();
        inflater.setInput(input, offset, length);
        try {
            int test = inflater.inflate(output, 0, outputLength);
            inflater.end();
            if (test < 0) {
                throw new RuntimeException("Inflate failed");
            }
            return test;
        } catch (DataFormatException dfex) {
            throw new RuntimeException("Inflate failed");
        }
    }

    @Override
    public byte[] encodeFloats(int codecIndex, int nRows, int nColumns, float fillValue, float[] values) {
        nCellsInTile = nRows * nColumns;
        wasDataEncoded = true;

        byte[] fillFlags = new byte[values.length];
        boolean[] valid = new boolean[values.length];

        // The fillValue is often a no-data code, though it could also be
        // a legitimate data value. We assume that it likely represents a
        // discontinuity and does not serve as a good predictor.
        // The "valid" array represents cells that are candidates for
        // predictors.
        //
        // In Java, the equals operator works properly for infinite values
        // but special handling is required for NaN (the IEEE-754 standard 
        // specifies multiple bit patters for NaN).  
        if (Float.isNaN(fillValue)) {
            for (int i = 0; i < values.length; i++) {
                if (Float.isNaN(values[i])) {
                    fillFlags[i] = 1;
                    valid[i] = false;
                } else {
                    fillFlags[i] = 0;
                    valid[i] = true;
                }
            }
        } else {
            for (int i = 0; i < values.length; i++) {
                if (values[i] == fillValue) {
                    fillFlags[i] = 1;
                    valid[i] = false;
                } else {
                    fillFlags[i] = 0;
                    valid[i] = true;
                }
            }
        }

        BitOutputStore bOutput = new BitOutputStore();
        BitSymbolCoder coder = new BitSymbolCoder();
        coder.encodeBitSymbols(bOutput, nRows, nColumns, fillFlags);
        byte[] pPack = bOutput.getEncodedText();

        CodeStore codeStore = new CodeStore(nCellsInTile);

        // For a description of the packing order that follows,
        // see the notes at the beginning of this file
        //
        // =============================================================
        // Find the first populated cell.  This becomes the seed
        float seed = 0;
        int row0 = -1;
        int col0 = 0;
        for (int i = 0; i < values.length; i++) {
            if (valid[i]) {
                seed = values[i];
                row0 = i / nColumns;
                col0 = i - row0 * nColumns;
                break;
            }
        }

        if (row0 == -1) {
            // the entire grid contains fill values.  No further action
            // is required.   Note that the Gridfour implementation does
            // not call a CODEC if all cells contain the fill value.
            // This block of code is intended for illustration purposes.
            int totalPack = 1 + 4 + pPack.length;
            byte[] packing = new byte[totalPack];
            packing[0] = (byte) codecIndex;
            packFloat(packing, 1, seed);
            System.arraycopy(pPack, 0, packing, 5, pPack.length);
            return packing;
        }

        // process the rest of row0 ------------------------------
        float firstValidInPriorRow = seed;
        float prior = seed;
        for (int iCol = col0 + 1; iCol < nColumns; iCol++) {
            int index = row0 * nColumns + iCol;
            if (valid[index]) {
                encodePrediction(values[index], prior, codeStore);
                prior = values[index];
            }
        }

        // process all subsequent rows
        for (int iRow = row0 + 1; iRow < nRows; iRow++) {
            // find the first valid cell in the row
            col0 = nColumns;  // will break loop if valid not found
            prior = firstValidInPriorRow;
            for (int iCol = 0; iCol < nColumns; iCol++) {
                int index = iRow * nColumns + iCol;
                if (valid[index]) {
                    col0 = iCol;
                    encodePrediction(values[index], prior, codeStore);
                    prior = values[index];
                    firstValidInPriorRow = values[index];
                    break;
                }
            }

            // process the rest of the row -----------------
            for (int iCol = col0 + 1; iCol < nColumns; iCol++) {
                int index = iRow * nColumns + iCol;
                if (valid[index]) {
                    encodePrediction(values[index], prior, codeStore);
                    prior = values[index];
                }
            }
        }

        byte[] cPack = doDeflate(codeStore.code, codeStore.nCode);

        int totalPack = 1 + 4 + pPack.length + cPack.length;

        byte[] packing = new byte[totalPack];
        packing[0] = (byte) codecIndex;
        packFloat(packing, 1, seed);
        System.arraycopy(pPack, 0, packing, 5, pPack.length);
        System.arraycopy(cPack, 0, packing, 5 + pPack.length, cPack.length);
        return packing;
    }

    @Override
    public float[] decodeFloats(int nRows, int nColumns, float fillValue, byte[] packing) throws IOException {
        nCellsInTile = nRows * nColumns;
        byte[] scratch = new byte[nCellsInTile * 5];

        float[] v = new float[nCellsInTile];
        Arrays.fill(v, fillValue);  // will overwrite cells with valid data

        float seed = this.unpackFloat(packing, 1);

        int offset = 5;
        // unpack the population flags ---------------------------
        BitInputStore input = new BitInputStore(packing, offset, packing.length - offset);
        BitSymbolCoder bitCoder = new BitSymbolCoder();
        byte[] fillFlags = bitCoder.decodeBitSymbols(input, nRows, nColumns);
        boolean[] valid = new boolean[fillFlags.length];
        int nValid = 0;
        for (int i = 0; i < fillFlags.length; i++) {
            if (fillFlags[i] == 0) {
                valid[i] = true;
                nValid++;
            }
        }

        if (nValid == 1) {
            // if the tile contains only one valid cell, then only
            // the seed is necessary to populate it.  
            for (int i = 0; i < valid.length; i++) {
                if (valid[i]) {
                    v[i] = seed;
                    break;
                }
            }
            return v;
        } else if (nValid == 0) {
            // No further action is required.
            return v;
        }

        int bytesUsed = (input.getPosition() + 7) / 8;
        offset += bytesUsed;
        int nDecoded = doInflate(packing, offset, packing.length - offset, scratch, scratch.length);
        if (nDecoded == 0) {
            // Gridfour does not normally store tiles that are fully populated
            // with the fill value.  But other implementations might.
            return v;
        }

        // For a description of the packing order that follows,
        // see the notes at the beginning of this file
        //
        // =============================================================
        //
        // find the first cell that will contain valid data and populate 
        // it with the seed value.  compute the indices for the first row
        // that will contain valid data.
        CodeStore codeStore = new CodeStore(scratch);
        int row0 = 0;
        int col0 = 0;
        for (int i = 0; i < valid.length; i++) {
            if (valid[i]) {
                row0 = i / nColumns;
                col0 = i - row0 * nColumns;
                v[i] = seed;
                break;
            }
        }

        // populate the rest of row0, starting a col0
        float firstValidInPriorRow = seed;
        float prior = seed;
        for (int iCol = col0 + 1; iCol < nColumns; iCol++) {
            int index = row0 * nColumns + iCol;
            if (valid[index]) {
                v[index] = decodePrediction(prior, codeStore);
                prior = v[index];
            }
        }

        // populate the rest of the rows in the grid --------------------
        for (int iRow = row0 + 1; iRow < nRows; iRow++) {
            // find the first valid cell in the row --------------
            col0 = nColumns;  // if no valid cells in row, this will break loop
            prior = firstValidInPriorRow;
            for (int iCol = 0; iCol < nColumns; iCol++) {
                int index = iRow * nColumns + iCol;
                if (valid[index]) {
                    v[index] = decodePrediction(prior, codeStore);
                    prior = v[index];
                    firstValidInPriorRow = prior;
                    col0 = iCol;
                    break;
                }
            }

            // populate all remaining valid cells in the row ----------------
            for (int iCol = col0 + 1; iCol < nColumns; iCol++) {
                int index = iRow * nColumns + iCol;
                if (valid[index]) {
                    v[index] = decodePrediction(prior, codeStore);
                    prior = v[index];
                }
            }
        }

        return v;
    }

    @Override
    public boolean implementsFloatingPointEncoding() {
        return true;
    }

    @Override
    public boolean implementsIntegerEncoding() {
        return false;
    }

}
