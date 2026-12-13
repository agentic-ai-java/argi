/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.agentic.ai.workflow.graph.store;

import io.github.agentic.ai.workflow.graph.store.stores.FileSystemStore;
import io.github.agentic.ai.workflow.graph.store.stores.MemoryStore;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class StoreRequestBuilderTest {

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void reusingSearchBuilderPreservesFirstPage(boolean fileBacked, @TempDir Path directory) {
		Store store = populatedStore(fileBacked, directory);
		StoreSearchRequest.Builder builder = StoreSearchRequest.builder().sortFields(List.of("key")).limit(1);
		StoreSearchRequest first = builder.offset(0).build();
		assertThat(store.searchItems(first).getItems()).extracting(StoreItem::getKey).containsExactly("a");

		StoreSearchRequest second = builder.offset(1).build();

		assertThat(store.searchItems(first).getItems()).extracting(StoreItem::getKey).containsExactly("a");
		assertThat(store.searchItems(second).getItems()).extracting(StoreItem::getKey).containsExactly("b");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void reusingNamespaceBuilderPreservesFirstPage(boolean fileBacked, @TempDir Path directory) {
		Store store = populatedStore(fileBacked, directory);
		NamespaceListRequest.Builder builder = NamespaceListRequest.builder().limit(1);
		NamespaceListRequest first = builder.offset(0).build();
		assertThat(store.listNamespaces(first)).containsExactly("a");

		NamespaceListRequest second = builder.offset(1).build();

		assertThat(store.listNamespaces(first)).containsExactly("a");
		assertThat(store.listNamespaces(second)).containsExactly("b");
	}

	@Test
	void builtRequestsRetainTheirFiltersAndOrdering() {
		List<String> namespace = new ArrayList<>(List.of("a"));
		List<String> fields = new ArrayList<>(List.of("key"));
		Map<String, Object> filter = new HashMap<>(Map.of("active", true));
		StoreSearchRequest search = StoreSearchRequest.builder().namespace(namespace).filter(filter)
			.query("term").sortFields(fields).ascending(false).build();
		NamespaceListRequest listing = NamespaceListRequest.builder().namespace(namespace).maxDepth(2).build();

		namespace.clear();
		fields.clear();
		filter.clear();

		assertThat(search.getNamespace()).containsExactly("a");
		assertThat(search.getFilter()).containsEntry("active", true);
		assertThat(search.getSortFields()).containsExactly("key");
		assertThat(search.getQuery()).isEqualTo("term");
		assertThat(search.isAscending()).isFalse();
		assertThat(listing.getNamespace()).containsExactly("a");
		assertThat(listing.getMaxDepth()).isEqualTo(2);
	}

	private static Store populatedStore(boolean fileBacked, Path directory) {
		Store store = fileBacked ? new FileSystemStore(directory) : new MemoryStore();
		for (String key : List.of("a", "b")) {
			store.putItem(StoreItem.of(List.of(key), key, Map.of("active", true)));
		}
		return store;
	}

}
