/* --------------------------------------------------------------------
 *
 * The MIT License
 *
 * Copyright (C) 2026  Gary W. Lucas.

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
 * ---------------------------------------------------------------------
 */

 /*
 * -----------------------------------------------------------------------
 *
 * Revision History:
 * Date     Name         Description
 * ------   ---------    -------------------------------------------------
 * 10/2026  G. Lucas     Initial implementation
 *
 * Notes:
 *
 * -----------------------------------------------------------------------
 */
package org.gridfour.compress.canonicalHuffman;

import java.util.Arrays;
import org.gridfour.io.BitInputStore;
import org.gridfour.io.BitOutputStore;

/**
 * Provides a compact way of storing a raster of one-bit symbols by combining
 * run-length code and Huffman coding.
 */
public class BitSymbolCoder {

    //  symbols for encoding data
    //     0   literal, one bit of value 0
    //     1   literal, one bit of value 1
    //     2   symbol for a run of length N.  This symbol
    //         is always followed by a set of bits giving the length of the run.
    //     3   symbol for a run extending to the end of a row
    //
    static final int RUN_LEN_N_BITS = 2;  // symbol for a run of length N
    static final int RUN_TO_ROW_END = 3;  // symbol for a run extending to end of row

    static final int RUN_LEN_BIT_SIZE = 7;  // number of bits to specify length N
    static final int RUN_LEN_BIT_RANGE = 1 << RUN_LEN_BIT_SIZE;
    static final int RUN_LEN_MIN = 3;
    static final int RUN_LEN_MAX = RUN_LEN_MIN + RUN_LEN_BIT_RANGE - 1;
    static final int SYMBOL_SET_SIZE = 4;

    private int[] collectSymbolCounts(int nRows, int nColumns, byte[] bitSymbols) {

        int[] count = new int[SYMBOL_SET_SIZE];

        int zForPriorRowCol0 = 0;
        for (int row = 0; row < nRows; row++) {
            boolean isFirstRunStored = false;
            int index0 = row * nColumns;
            int z0 = bitSymbols[index0] & 1;
            int col = 0;
            if (z0 != zForPriorRowCol0) {
                count[z0]++;
                col = 1;
            }
            zForPriorRowCol0 = z0;
            int zPrior = z0;

            while (col < nColumns) {
                int col0 = col;
                int zForRun = bitSymbols[index0 + col] & 1;
                int z = zForRun;
                for (col = col + 1; col < nColumns; col++) {
                    z = bitSymbols[index0 + col] & 1;
                    if (z != zForRun) {
                        break;
                    }
                }
                int n = col - col0;
                if (zForRun != zPrior) {
                    if (!isFirstRunStored && n >= RUN_LEN_MIN) {
                        // The length is long enough to store a complete run
                        // but a value symbol is also required.  We store the value
                        // symbol and then decrease n by one.  It is possible that
                        // it may no longer be long enough to create a run, but that
                        // will be handled below.
                        count[zForRun]++;
                        n--;
                    }
                }
                zPrior = zForRun;
                if (col == nColumns) {
                    // the run continues to the end of the row
                    count[RUN_TO_ROW_END]++;
                    break;
                }

                while (n > 0) {
                    if (n < RUN_LEN_MIN) {
                        // run length is too short, just store value
                        count[zForRun]++;
                        n--;
                    } else if (n < RUN_LEN_MAX) {
                        isFirstRunStored = true;
                        count[RUN_LEN_N_BITS]++;
                        n = 0;
                    } else if (n == RUN_LEN_MAX) {
                        // special case, relatively unusual.  Since the length value
                        // RUN_LEN_MAX is assigned a special meaning, we cannot store
                        // a run of that length.  So we adjust things.
                        isFirstRunStored = true;
                        count[RUN_LEN_N_BITS]++;
                        count[zForRun]++;
                        n = 0;
                    } else {
                        // n is greater than run-length-max
                        // write the full run-len-max value and then loop
                        // around to process remaining portion of the run.
                        isFirstRunStored = true;
                        count[RUN_LEN_N_BITS]++;
                        n -= RUN_LEN_MAX;
                    }
                }

                // being collecting elements for next run
                zForRun = z;
            }

        }  // end of loop row < nRows

        return count;
    }

    /**
     * Encodes a raster (grid) of one-bit symbols using a combination of
     * run-length codes and Huffman coding. Input is accepted from an array of
     * bytes with the assumption that the low-order bit of each byte is
     * significant and other bits are to be ignored.
     *
     * @param output The storage for recording results
     * @param nRows number of rows in the raster
     * @param nColumns number of columns in the raster
     * @param bitSymbols the input bit symbols given in row-major order.
     */
    public void encodeBitSymbols(BitOutputStore output, int nRows, int nColumns, byte[] bitSymbols) {
        boolean uniformSymbols = true;
        byte bitSymbol0 = bitSymbols[0];
        for (int i = 1; i < bitSymbols.length; i++) {
            if (bitSymbols[i] != bitSymbol0) {
                uniformSymbols = false;
                break;
            }
        }
        if (uniformSymbols) {
            output.appendBit(1);
            output.appendBit(bitSymbol0);
            return;
        }

        // The TreeBuilder class requires at least two symbols in order to
        // construct a valid Huffman tree.  Since we eliminated the uniform symbol
        // case, we know that we have more than one symbol.
        output.appendBit(0);

        int[] counts = collectSymbolCounts(nRows, nColumns, bitSymbols);

        SymbolNode[] nodes = new SymbolNode[counts.length];
        for (int i = 0; i < counts.length; i++) {
            nodes[i] = new SymbolNode(i);
            nodes[i].count = counts[i];
        }

        TreeBuilder builder = new TreeBuilder();
        builder.buildTree(nodes);
        for (int i = 0; i < nodes.length; i++) {
            output.appendBits(2, nodes[i].nBitsInCode);
        }

        int zForPriorRowCol0 = 0;
        for (int row = 0; row < nRows; row++) {
            boolean isFirstRunStored = false;
            int index0 = row * nColumns;
            int z0 = bitSymbols[index0] & 1;
            int col = 0;

            if (z0 != zForPriorRowCol0) {
                builder.writeOneSymbol(output, z0);
                col = 1;
            }
            zForPriorRowCol0 = z0;
            int zPrior = z0;

            while (col < nColumns) {
                int col0 = col;
                int zForRun = bitSymbols[index0 + col] & 1;
                for (col = col + 1; col < nColumns; col++) {
                    int z = bitSymbols[index0 + col] & 1;
                    if (z != zForRun) {
                        break;
                    }
                }
                int n = col - col0;
                if (zForRun != zPrior) {
                    if (!isFirstRunStored) {
                        if (n >= RUN_LEN_MIN) {
                            // The length is long enough to store a complete run
                            // but a value symbol is also required.  We store the value
                            // symbol and then decrease n by one.  It is possible that
                            // it may no longer be long enough to create a run, but that
                            // will be handled below.
                            builder.writeOneSymbol(output, zForRun);
                            n--;
                        } else if (col == nColumns) {
                            // The length is less than needed for a n-bit run, but
                            // does run to the end of the column.  It could be 1, 2, or 3.
                            // if it is one, then col0 will be the last column in the row
                            // and storing the z value will complete the row.
                            builder.writeOneSymbol(output, zForRun);
                            n--;
                            if (n == 0) {
                                break; // breaks the column loop.
                            }
                        }
                    }
                }

                zPrior = zForRun;
                if (col == nColumns) {
                    builder.writeOneSymbol(output, RUN_TO_ROW_END);
                    break;  // break the column loop
                }

                while (n > 0) {
                    if (n < RUN_LEN_MIN) {
                        // run length is too short, just store value
                        builder.writeOneSymbol(output, zForRun);
                        n--;
                    } else if (n < RUN_LEN_MAX) {
                        isFirstRunStored = true;
                        builder.writeOneSymbol(output, RUN_LEN_N_BITS);
                        output.appendBits(RUN_LEN_BIT_SIZE, n - RUN_LEN_MIN);
                        n = 0;
                    } else if (n == RUN_LEN_MAX) {
                        // special case, relatively unusual.  Since the length value
                        // RUN_LEN_MAX is assigned a special meaning, we cannot store
                        // a run of that length.  So we adjust things.
                        isFirstRunStored = true;
                        builder.writeOneSymbol(output, RUN_LEN_N_BITS);
                        output.appendBits(RUN_LEN_BIT_SIZE, RUN_LEN_MAX - RUN_LEN_MIN - 1);
                        builder.writeOneSymbol(output, zForRun);
                        n = 0;
                    } else {
                        // n is greater than run-length-max
                        // write the full run-len-max value and then loop
                        // around to process remaining portion of the run.
                        isFirstRunStored = true;
                        builder.writeOneSymbol(output, RUN_LEN_N_BITS);
                        output.appendBits(RUN_LEN_BIT_SIZE, RUN_LEN_MAX - RUN_LEN_MIN);
                        n -= RUN_LEN_MAX;
                    }
                }

            }

        }  // end of loop row < nRows

        // A diagnostic that is no longer needed. Checks the packing to make
        // sure that it produces the same number of values as the input
        // checkCountsForPacking(output, initialOutputPos, nRows, nColumns, counts);
    }

    /**
     * Extracts the encoded bit symbols from the input store. The resulting
     * array stores the content of the extracted data in the low order bit of
     * each individual element in the array.
     *
     * @param input a valid instance with position set to the beginning of the
     * input (multiple inputs can be concatenated together)
     * @param nRows the number pf rows in the associated raster
     * @param nColumns the number of columns in the associated raster
     * @return an array of bytes one for each cell in row-major order/
     */
    public byte[] decodeBitSymbols(BitInputStore input, int nRows, int nColumns) {
        int n = nRows * nColumns;
        byte[] c = new byte[n];
        int storageFlag = input.getBit();
        if (storageFlag == 1) {
            // uniform value
            int value = input.getBit();
            if (value == 1) {
                Arrays.fill(c, (byte) 1);
            }
            return c;
        }

        int[] pathLen = new int[SYMBOL_SET_SIZE];
        for (int i = 0; i < SYMBOL_SET_SIZE; i++) {
            pathLen[i] = input.getBits(2);
        }

        CanonHuffTreeDecoder decoder = new CanonHuffTreeDecoder(pathLen, true);

        int zForPriorRowCol0 = 0;
        int zForRun;
        boolean isFirstRunProcessed;
        for (int row = 0; row < nRows; row++) {
            int index0 = row * nColumns;
            isFirstRunProcessed = false;
            zForRun = zForPriorRowCol0;
            int col = 0;
            while (col < nColumns) {
                int code = decoder.decodeOneSymbol(input);
                switch (code) {
                    case 0:
                    case 1:
                        zForRun = code;
                        c[index0 + col] = (byte) code;
                        col++;
                        break;
                    case RUN_LEN_N_BITS:
                        byte bValue = (byte) zForRun;
                        if (isFirstRunProcessed) {
                            zForRun ^= 1;
                            bValue = (byte) zForRun;
                        }
                        isFirstRunProcessed = true;

                        int k = input.getBits(RUN_LEN_BIT_SIZE) + RUN_LEN_MIN;
                        if (k < RUN_LEN_MAX) {
                            for (int i = 0; i < k; i++) {
                                c[index0 + col] = bValue;
                                col++;
                            }
                        } else {
                            // The full length of the run was too large to fit into
                            // the number of bits we specified for encoding values.
                            // But it was too small to take the run out to the end of the row.
                            // So we break the run into multiple segements.  RUN_LEN_MAX is used
                            // to indicate that more will follow.  There could be multiple
                            // segments of length RUN_LEN_MAX, but the last segment will always
                            // be smaller.   Also note that we embed this loop within the main
                            // loop because all the segements have the same bit value.
                            // So the usual zForRun logic only gets applied once for the
                            // sequence.

                            while (true) {
                                for (int i = 0; i < k; i++) {
                                    c[index0 + col] = bValue;
                                    col++;
                                }
                                if (k < RUN_LEN_MAX) {
                                    break;
                                }
                                // The next code should always be either another run-length
                                // or an explicit code if the original run length was only
                                // one to three values longer than the RUN_LEN_MAX value.
                                // note that the next code should never be RUN_TO_ROW_END.
                                code = decoder.decodeOneSymbol(input);
                                if (code == 0 || code == 1) {
                                    zForRun = code;
                                    c[index0 + col] = (byte) code;
                                    col++;
                                    break;
                                }
                                k = input.getBits(RUN_LEN_BIT_SIZE) + RUN_LEN_MIN;
                            }
                        }

                        break;
                    case RUN_TO_ROW_END:
                        // run to the end of the row.
                        if (isFirstRunProcessed) {
                            zForRun ^= 1;
                        }
                        for (int i = col; i < nColumns; i++) {
                            c[index0 + col] = (byte) zForRun;
                            col++;
                        }
                        break;
                    default:
                        break; // should enver get here
                }
            }
            zForPriorRowCol0 = c[index0];
        }

        return c;
    }

    // A diagnostic that is no longer needed. Checks the packing to make
    // sure that it produces the same number of values as the input
    //private boolean checkCountsForPacking(BitOutputStore output, int initialOutputPos, int nRows, int nColumns, int[] counts) {
    //
    //    int[] check = new int[4];
    //    BitInputStore input = new BitInputStore(output.getEncodedText());
    //    for (int i = 0; i < initialOutputPos; i++) {
    //        input.getBit();  // ignore value
    //    }
    //
    //    int storageFlag = input.getBit();
    //    if (storageFlag == 1) {
    //        return true;
    //    }
    //
    //    int[] pathLen = new int[SYMBOL_SET_SIZE];
    //    for (int i = 0; i < SYMBOL_SET_SIZE; i++) {
    //        pathLen[i] = input.getBits(2);
    //    }
    //
    //    CanonHuffTreeDecoder decoder = new CanonHuffTreeDecoder(pathLen, true);
    //
    //    for (int row = 0; row < nRows; row++) {
    //        int col = 0;
    //        while (col < nColumns) {
    //            int code = decoder.decodeOneSymbol(input);
    //            check[code]++;
    //            switch (code) {
    //                case 0:
    //                case 1:
    //                    col++;
    //                    break;
    //                case RUN_LEN_N_BITS:
    //                    int k = input.getBits(RUN_LEN_BIT_SIZE) + RUN_LEN_MIN;
    //                    col += k;
    //                    break;
    //                case RUN_TO_ROW_END:
    //                    col = nColumns;
    //                    break;
    //                default:
    //                    break; // should enver get here
    //            }
    //        }
    //    }
    //
    //    for (int i = 0; i < 4; i++) {
    //        if (check[i] != counts[i]) {
    //            return false;
    //        }
    //    }
    //    return true;
    //}
}
