package com.servicepilot.product;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface ProductCatalogMapper {

    @Select("""
            SELECT id, sku, name, model
            FROM product
            WHERE sku = #{sku} AND status = 'ACTIVE'
            """)
    @Results(id = "catalogProduct")
    @ConstructorArgs({
            @Arg(column = "id", javaType = BigInteger.class),
            @Arg(column = "sku", javaType = String.class),
            @Arg(column = "name", javaType = String.class),
            @Arg(column = "model", javaType = String.class)
    })
    Optional<Product> findActiveBySku(@Param("sku") String sku);

    @Select("""
            <script>
            SELECT id, sku, name, model
            FROM product
            WHERE status = 'ACTIVE'
            <if test="beforeId != null">
                AND id &lt; #{beforeId}
            </if>
            ORDER BY id DESC
            LIMIT #{fetchLimit}
            </script>
            """)
    @ResultMap("catalogProduct")
    List<Product> listActive(@Param("beforeId") BigInteger beforeId, @Param("fetchLimit") int fetchLimit);

    @Insert("""
            INSERT INTO product (sku, name, model, status, created_at, updated_at)
            VALUES (#{sku}, #{name}, #{model}, 'ACTIVE', #{now}, #{now})
            """)
    void insert(@Param("sku") String sku, @Param("name") String name, @Param("model") String model,
                @Param("now") LocalDateTime now);

    String DETAILS_SQL = "SELECT id, sku, name, model, status FROM product WHERE id = #{productId}";

    @Select(DETAILS_SQL)
    @Results(id = "productDetails")
    @ConstructorArgs({
            @Arg(column = "id", javaType = BigInteger.class),
            @Arg(column = "sku", javaType = String.class),
            @Arg(column = "name", javaType = String.class),
            @Arg(column = "model", javaType = String.class),
            @Arg(column = "status", javaType = String.class)
    })
    Optional<StoredProduct> findDetails(@Param("productId") BigInteger productId);

    @Select(DETAILS_SQL + " FOR UPDATE")
    @ResultMap("productDetails")
    Optional<StoredProduct> lockById(@Param("productId") BigInteger productId);

    @Update("UPDATE product SET name = #{name}, model = #{model}, updated_at = #{now} WHERE id = #{productId}")
    void editDetails(@Param("productId") BigInteger productId, @Param("name") String name, @Param("model") String model,
                     @Param("now") LocalDateTime now);

    @Update("UPDATE product SET status = #{status}, updated_at = #{now} WHERE id = #{productId}")
    void updateStatus(@Param("productId") BigInteger productId, @Param("status") String status,
                      @Param("now") LocalDateTime now);

    record Product(BigInteger id, String sku, String name, String model) {}

    record StoredProduct(BigInteger id, String sku, String name, String model, String status) {}
}
